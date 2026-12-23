package dev.blackmarlin.network;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.client.DeviceContext;
import dev.blackmarlin.core.client.Flag;
import dev.blackmarlin.core.client.Network;
import dev.blackmarlin.core.client.NetworkContext;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * The networks callers come from (ADR 0059): what the IP database files and the Tor exit list say
 * about the caller's address, for {@link NetworkContext}, and one sighting per account, device and
 * address, so business logic can tell a new place from a usual one.
 *
 * <pre>{@code
 * @Provides
 * static Networks networks(Db db, Config config) {
 *     return Networks.builder(new DatabaseSightingStore(db)).fromConfig(config).build();
 * }
 * }</pre>
 *
 * <p>Sightings are written after the handler, for signed-in callers, at most once per
 * {@code marlin.network.touch-every} for each account, device and address in each instance, off
 * the request's thread. Requests in between cost a look in memory.
 */
public final class Networks {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.network");
    private static final int REMEMBERED = 10_000;
    private static final String DEVICE_HEADER = "X-Device-Id";

    private final SightingStore store;
    private final IpDatabase asn;
    private final IpDatabase city;
    private final TorExits tor;
    private final Duration newFor;
    private final Duration touchEvery;
    private final Duration retention;
    private final Clock clock;
    private final Executor writer;
    private final Map<String, Instant> written = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
            return size() > REMEMBERED;
        }
    };
    private volatile NetworkIntelligence intelligence;
    private volatile Supplier<String> deviceId = () -> "";
    private volatile NetworkContext context;
    private volatile Instant lastPrune = Instant.EPOCH;
    private volatile boolean warnedLookup;

    private Networks(Builder b) {
        this.store = b.store;
        this.asn = b.asn;
        this.city = b.city;
        this.tor = b.tor;
        this.intelligence = b.intelligence;
        this.newFor = b.newFor;
        this.touchEvery = b.touchEvery;
        this.retention = b.retention;
        this.clock = b.clock;
        this.writer = b.writer;
    }

    /** Starts a builder over where sightings are kept. */
    public static Builder builder(SightingStore store) {
        return new Builder(store);
    }

    /** What the IP database files say about an address; {@link IpDetails#NONE} without files. */
    public IpDetails lookup(String ip) {
        IpDetails found = IpDetails.NONE;
        try {
            if (asn != null) {
                found = asn.lookup(ip).map(IpDetails::fromAsn).orElse(IpDetails.NONE);
            }
            if (city != null) {
                found = found.or(city.lookup(ip).map(IpDetails::fromCity).orElse(IpDetails.NONE));
            }
        } catch (IllegalStateException e) {
            if (!warnedLookup) {
                warnedLookup = true;
                LOG.log(System.Logger.Level.WARNING, e.getMessage());
            }
        }
        return found;
    }

    /** The Tor exit list, or null when it's turned off. */
    public TorExits tor() {
        return tor;
    }

    /** The account's sightings, most recent first, for a "where you've signed in" screen. */
    public List<Sighting> sightings(String accountId) {
        return store.forAccount(accountId);
    }

    /** The latest sightings of every account, for the Dev UI. */
    public List<Sighting> recent(int limit) {
        return store.recent(limit);
    }

    /** Deletes the account's sightings, such as when the account is deleted. */
    public int forget(String accountId) {
        synchronized (written) {
            written.keySet().removeIf(k -> k.startsWith(accountId + "\n"));
        }
        return store.forget(accountId);
    }

    // ------------------------------------------------------------------ NetworkContext

    /** The network of a request, for {@link NetworkContext}. */
    public Network resolve(Context ctx) {
        String ip = ctx.clientAddress();
        Network observed = Network.ofAddress(ip);
        if (observed.version() == 0) {
            return observed;
        }
        IpDetails details = lookup(ip);
        Flag torFlag = tor == null ? Flag.UNKNOWN : tor.contains(ip).map(Flag::lookedUp).orElse(Flag.UNKNOWN);
        NetworkIntelligence.Verdict verdict = verdict(ip);
        boolean newForAccount = Principal.current(ctx).map(p -> isNew(p.subject(), ip)).orElse(false);
        return new Network(ip, observed.version(), details.asn(), details.isp(), details.country(), details.region(), details.city(),
            torFlag, flag(verdict.vpn()), flag(verdict.proxy()), flag(verdict.hosting()), newForAccount);
    }

    private NetworkIntelligence.Verdict verdict(String ip) {
        NetworkIntelligence source = intelligence;
        if (source == null) {
            return NetworkIntelligence.Verdict.UNKNOWN;
        }
        try {
            NetworkIntelligence.Verdict verdict = source.lookup(ip);
            return verdict == null ? NetworkIntelligence.Verdict.UNKNOWN : verdict;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "NetworkIntelligence failed for an address; it counts as unknown: " + e.getMessage());
            return NetworkIntelligence.Verdict.UNKNOWN;
        }
    }

    private static Flag flag(Boolean value) {
        return value == null ? Flag.UNKNOWN : Flag.lookedUp(value);
    }

    /** New: first seen on the address within new-for. An account's first address is never new. */
    private boolean isNew(String accountId, String ip) {
        Optional<Instant> first = store.firstSeen(accountId, ip);
        if (first.isPresent()) {
            return first.get().plus(newFor).isAfter(clock.instant());
        }
        return store.any(accountId);
    }

    // ------------------------------------------------------------------ after each request

    /**
     * Records the request's sighting when it's due. marlin-network calls it after each handler;
     * call it yourself only for requests that don't reach one.
     */
    public void afterRequest(Context ctx) {
        Optional<Principal> caller = Principal.current(ctx);
        String ip = ctx.clientAddress();
        if (caller.isEmpty() || ip == null || ip.isEmpty()) {
            return;
        }
        String account = caller.get().subject();
        Instant now = clock.instant();
        String key = account + "\n" + ip + "\n" + ctx.header(DEVICE_HEADER).map(String::hashCode).orElse(0);
        synchronized (written) {
            Instant last = written.get(key);
            if (last != null && last.plus(touchEvery).isAfter(now)) {
                return;
            }
            written.put(key, now);
        }
        NetworkContext networks = context;
        Network network = networks != null ? networks.current() : resolve(ctx);
        String device = deviceId.get();
        Sighting sighting = new Sighting(UUID.randomUUID().toString(), account, device, network.ip(), network.version(),
            new IpDetails(network.asn(), network.isp(), network.country(), network.region(), network.city()),
            network.tor().known() ? network.tor().value() : null, network.vpn().known() ? network.vpn().value() : null,
            network.proxy().known() ? network.proxy().value() : null, network.hosting().known() ? network.hosting().value() : null,
            now, now, 1);
        writer.execute(() -> {
            try {
                store.seen(sighting);
                prune(now);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "A network sighting wasn't saved: " + e.getMessage());
            }
        });
    }

    /** Deletes sightings unseen for {@code marlin.network.retention}, at most once a day. */
    private void prune(Instant now) {
        if (lastPrune.plus(Duration.ofDays(1)).isAfter(now)) {
            return;
        }
        lastPrune = now;
        store.deleteNotSeenSince(now.minus(retention));
    }

    // ------------------------------------------------------------------ Dev UI

    /** What the Dev UI's Networks section shows: the sources and the latest sightings of every account. */
    Map<String, Object> devStatus(int limit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asnDatabase", file(asn));
        out.put("cityDatabase", file(city));
        Map<String, Object> exits = new LinkedHashMap<>();
        exits.put("enabled", tor != null);
        exits.put("loaded", tor != null && tor.loaded());
        exits.put("addresses", tor == null ? 0 : tor.size());
        out.put("tor", exits);
        out.put("intelligence", intelligence != null);
        out.put("newFor", newFor.toString());
        out.put("touchEvery", touchEvery.toString());
        out.put("retention", retention.toString());
        out.put("sightings", store.recent(limit));
        return out;
    }

    private static Map<String, Object> file(IpDatabase database) {
        if (database == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", database.type());
        out.put("built", database.built().orElse(null));
        return out;
    }

    // ------------------------------------------------------------------ connected by NetworkFeature

    /** Where the device and the request's network come from. NetworkFeature calls it. */
    void connect(DeviceContext devices, NetworkContext networks) {
        this.deviceId = () -> devices.id().orElse("");
        this.context = networks;
    }

    /** The provider of VPN, proxy and hosting verdicts, unless the builder set one. */
    void intelligenceIfUnset(NetworkIntelligence fallback) {
        if (intelligence == null) {
            intelligence = fallback;
        }
    }

    /** Builds {@link Networks}. */
    public static final class Builder {

        private final SightingStore store;
        private IpDatabase asn;
        private IpDatabase city;
        private TorExits tor;
        private NetworkIntelligence intelligence;
        private Duration newFor = Duration.ofDays(1);
        private Duration touchEvery = Duration.ofMinutes(5);
        private Duration retention = Duration.ofDays(90);
        private Clock clock = Clock.systemUTC();
        private Executor writer = command -> Thread.ofVirtual().name("marlin-network-sighting").start(command);

        private Builder(SightingStore store) {
            this.store = java.util.Objects.requireNonNull(store, "store");
        }

        /**
         * Reads {@code marlin.network.*}: {@code asn-database} and {@code city-database} (paths to
         * {@code .mmdb} files; empty for none), {@code tor.enabled} (default true), {@code tor.url},
         * {@code tor.refresh-every} (P1D), {@code new-for} (P1D), {@code touch-every} (PT5M) and
         * {@code retention} (P90D).
         */
        public Builder fromConfig(Config config) {
            config.get("marlin.network.asn-database").filter(p -> !p.isBlank())
                .ifPresent(p -> asn = open("marlin.network.asn-database", p, "GeoLite2-ASN.mmdb"));
            config.get("marlin.network.city-database").filter(p -> !p.isBlank())
                .ifPresent(p -> city = open("marlin.network.city-database", p, "GeoLite2-City.mmdb or GeoLite2-Country.mmdb"));
            if (config.getBoolean("marlin.network.tor.enabled", true)) {
                tor = TorExits.from(URI.create(config.getString("marlin.network.tor.url", TorExits.LIST.toString())),
                    config.getDuration("marlin.network.tor.refresh-every", Duration.ofDays(1)));
            }
            newFor = config.getDuration("marlin.network.new-for", newFor);
            touchEvery = config.getDuration("marlin.network.touch-every", touchEvery);
            retention = config.getDuration("marlin.network.retention", retention);
            return this;
        }

        private static IpDatabase open(String key, String path, String example) {
            Path file = Path.of(path);
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException(key + " is " + path + ", but there's no file there. Download " + example
                    + " (MaxMind's GeoLite2 files are free with an account) and set the path, or leave " + key + " empty.");
            }
            try {
                return IpDatabase.open(file);
            } catch (IOException e) {
                throw new UncheckedIOException(key + " (" + path + ") can't be read: " + e.getMessage(), e);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(key + ": " + e.getMessage(), e);
            }
        }

        /** The ASN file, for the ASN and ISP. */
        public Builder asnDatabase(IpDatabase database) {
            this.asn = database;
            return this;
        }

        /** The city or country file, for the country, region and city. */
        public Builder cityDatabase(IpDatabase database) {
            this.city = database;
            return this;
        }

        /** The Tor exit list, or null for none. */
        public Builder tor(TorExits tor) {
            this.tor = tor;
            return this;
        }

        /** VPN, proxy and hosting verdicts; otherwise a provided {@link NetworkIntelligence} is used. */
        public Builder intelligence(NetworkIntelligence intelligence) {
            this.intelligence = intelligence;
            return this;
        }

        /** How long after the first sighting {@code isNewForAccount()} stays true. */
        public Builder newFor(Duration newFor) {
            this.newFor = newFor;
            return this;
        }

        /** How often each account, device and address is written. */
        public Builder touchEvery(Duration touchEvery) {
            this.touchEvery = touchEvery;
            return this;
        }

        /** How long unseen sightings are kept. */
        public Builder retention(Duration retention) {
            this.retention = retention;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /** Where sightings are written; tests pass {@code Runnable::run}. */
        public Builder writer(Executor writer) {
            this.writer = writer;
            return this;
        }

        public Networks build() {
            return new Networks(this);
        }
    }
}
