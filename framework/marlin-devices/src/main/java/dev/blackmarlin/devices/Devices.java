package dev.blackmarlin.devices;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.SignInDevices;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.client.Device;
import dev.blackmarlin.core.client.DeviceContext;
import dev.blackmarlin.core.client.Flag;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.RequestScope;
import dev.blackmarlin.security.ApiKeys;
import dev.blackmarlin.security.Sessions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The devices signed in to each account (ADR 0059): a list for the account's owner, renaming,
 * signing a device out, new-device rules at sign-in, and trusted devices that skip the second
 * factor.
 *
 * <ul>
 *   <li>The client holds a random key and sends it as {@code X-Device-Id} on every request; the
 *       generated TypeScript client does. Only its SHA-256 hash is stored.
 *   <li>It sends what it declares about the device ({@link DeviceDetails}) as {@code X-Marlin-Device}
 *       once per session and when it changes.
 *   <li>A device becomes the account's at sign-in, with the refresh-token family or session it
 *       started, so signing it out ends them.
 *   <li>An account's first device is never "new": registering and signing in isn't a new-device event.
 * </ul>
 *
 * <pre>{@code
 * @Provides
 * static Devices devices(Db db, Config config) {
 *     return Devices.builder(new DatabaseDeviceStore(db)).fromConfig(config).build();
 * }
 * }</pre>
 *
 * marlin-devices connects it to {@link Accounts}, {@link Sessions}, {@link DeviceContext} and
 * marlin-mail as the app starts.
 */
public final class Devices implements SignInDevices {

    /** The header the client's device key comes in. */
    public static final String KEY_HEADER = "X-Device-Id";
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_-]{22,128}");

    private final DeviceStore store;
    private final Clock clock;
    private final NewDevicePolicy policy;
    private final Duration trustFor;
    private final Duration newFor;
    private final Duration touchEvery;
    private final Map<String, Instant> touched = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
            return size() > 10_000;
        }
    };
    private final Duration retention;
    private volatile Accounts accounts;
    private volatile Sessions sessions;
    private volatile NewDeviceNotice notice;
    private volatile DeviceContext context;
    private volatile Instant pruned = Instant.EPOCH;

    private Devices(Builder b) {
        this.store = b.store;
        this.clock = b.clock;
        this.policy = b.policy;
        this.trustFor = b.trustFor;
        this.newFor = b.newFor;
        this.touchEvery = b.touchEvery;
        this.retention = b.retention;
        this.notice = b.notice;
    }

    public static Builder builder(DeviceStore store) {
        return new Builder(store);
    }

    /** What happens on a new device: {@code marlin.devices.new-device}. */
    public NewDevicePolicy policy() {
        return policy;
    }

    // ------------------------------------------------------------------ for the account's owner

    /** The account's devices, most recently seen first, with the one this request comes from marked. */
    public List<AccountDevice> list(String accountId) {
        String current = currentKeyHash();
        Instant now = clock.instant();
        return store.forAccount(accountId).stream().map(d -> AccountDevice.of(d, d.keyHash().equals(current), now)).toList();
    }

    /** The device this request comes from, when it's one of the account's. */
    public Optional<AccountDevice> current(String accountId) {
        String hash = currentKeyHash();
        return hash == null ? Optional.empty() : store.find(accountId, hash).map(d -> AccountDevice.of(d, true, clock.instant()));
    }

    /** Renames one of the account's devices. 400 for an empty or long name, 404 when it isn't the account's. */
    public AccountDevice rename(String accountId, String deviceId, String name) {
        String clean = name == null ? "" : name.strip();
        if (clean.isEmpty() || clean.length() > 100 || clean.codePoints().anyMatch(Character::isISOControl)) {
            throw HttpStatusException.badRequest("A device's name has 1 to 100 characters, such as \"Work laptop\".");
        }
        StoredDevice renamed = owned(accountId, deviceId).named(clean);
        store.update(renamed);
        Audit.success("device.renamed", accountId, Map.of("device", deviceId));
        return AccountDevice.of(renamed, renamed.keyHash().equals(currentKeyHash()), clock.instant());
    }

    /**
     * Signs one of the account's devices out: its refresh tokens and sessions stop working, and it
     * isn't trusted any more. Access tokens it already holds work until they expire. Signing in
     * on it again brings it back. 404 when it isn't the account's.
     */
    public AccountDevice signOut(String accountId, String deviceId) {
        StoredDevice device = owned(accountId, deviceId);
        endSignIns(device);
        StoredDevice out = device.signedOut(clock.instant());
        store.update(out);
        Audit.success("device.signed-out", accountId, Map.of("device", deviceId));
        return AccountDevice.of(out, out.keyHash().equals(currentKeyHash()), clock.instant());
    }

    /** Signs out every device of the account except the one this request comes from; returns how many. */
    public int signOutOthers(String accountId) {
        String current = currentKeyHash();
        int count = 0;
        for (StoredDevice device : store.forAccount(accountId)) {
            if (!device.keyHash().equals(current) && device.signedOutAt() == null) {
                signOut(accountId, device.id());
                count++;
            }
        }
        return count;
    }

    /**
     * Trusts the device this request comes from for {@code marlin.devices.trust-for}: signing in on
     * it then skips the second factor. The caller must have signed in with one; 403 otherwise, and
     * 409 when the request comes from no device of theirs.
     */
    public AccountDevice trustCurrent(String accountId) {
        Context ctx = RequestScope.current();
        boolean secondFactor = Principal.current(ctx).map(p -> p.claims().get("amr") instanceof Collection<?> amr
            && amr.contains("mfa")).orElse(false);
        if (!secondFactor) {
            throw new HttpStatusException(403, "Trusting a device needs a sign-in with a second factor. Sign in with one, or"
                + " confirm one with step-up, then try again.");
        }
        String hash = currentKeyHash();
        StoredDevice device = (hash == null ? Optional.<StoredDevice>empty() : store.find(accountId, hash))
            .orElseThrow(() -> HttpStatusException.conflict("This request doesn't come from one of your devices: the client"
                + " sends none in " + KEY_HEADER + ". The generated TypeScript client sends it once the app has devices."));
        StoredDevice trusted = device.trusted(clock.instant().plus(trustFor));
        store.update(trusted);
        Audit.success("device.trusted", accountId, Map.of("device", device.id(), "for", trustFor));
        return AccountDevice.of(trusted, true, clock.instant());
    }

    /** Stops trusting one of the account's devices, so signing in on it asks for the second factor again. */
    public AccountDevice untrust(String accountId, String deviceId) {
        StoredDevice device = owned(accountId, deviceId).trusted(null);
        store.update(device);
        Audit.success("device.untrusted", accountId, Map.of("device", deviceId));
        return AccountDevice.of(device, device.keyHash().equals(currentKeyHash()), clock.instant());
    }

    // ------------------------------------------------------------------ sign-in (SignInDevices)

    @Override
    public Ask check(Account account, boolean hasSecondFactor) {
        String hash = currentKeyHash();
        Optional<StoredDevice> known = hash == null ? Optional.empty() : store.find(account.id(), hash);
        if (known.isPresent() && known.get().signedOutAt() == null) {
            return hasSecondFactor && known.get().isTrusted(clock.instant()) ? Ask.SKIP_SECOND_FACTOR : Ask.AS_USUAL;
        }
        if (store.count(account.id()) == 0) {
            return Ask.AS_USUAL;
        }
        return switch (policy) {
            case ALLOW, NOTIFY -> Ask.AS_USUAL;
            case STEP_UP -> Ask.SECOND_FACTOR;
            case BLOCK -> {
                Audit.denied("device.blocked", account.id(), Map.of("reason", hash == null ? "no-device-key" : "new-device"));
                throw new HttpStatusException(403, "Signing in on a new device is turned off for this app. Sign in on a"
                    + " device you've used before.");
            }
        };
    }

    @Override
    public void signedIn(Account account, String family, String sessionIdHash, List<String> amr) {
        Context ctx = RequestScope.find().orElse(null);
        String hash = ctx == null ? null : keyHash(ctx);
        if (hash == null) {
            Audit.success("device.unknown", account.id(), Map.of("reason", "no-device-key"));
            return;
        }
        Instant now = clock.instant();
        DeviceDetails declared = DeviceDetails.parse(ctx.header(DeviceDetails.HEADER).orElse(null));
        Optional<StoredDevice> existing = store.find(account.id(), hash);
        boolean firstDevice = existing.isEmpty() && store.count(account.id()) == 0;
        StoredDevice device;
        boolean announce;
        if (existing.isPresent()) {
            StoredDevice before = existing.get();
            announce = before.signedOutAt() != null;
            device = before.withDetails(declared.over(before.details())).seen(now).signedOut(null);
            store.update(device);
        } else {
            device = new StoredDevice(UUID.randomUUID().toString(), account.id(), hash, declared.name(), declared, now, now, null,
                null);
            store.insert(device);
            announce = !firstDevice;
            Audit.success("device.new", account.id(), Map.of("device", device.id(), "first", firstDevice));
        }
        store.link(device.id(), new DeviceStore.SignIn(family, sessionIdHash), now);
        DeviceContext devices = context;
        if (devices != null) {
            devices.forget();
        }
        NewDeviceNotice tell = notice;
        if (announce && policy == NewDevicePolicy.NOTIFY && tell != null) {
            try {
                tell.newDevice(account, AccountDevice.of(device, true, now), ctx.clientAddress());
            } catch (RuntimeException e) {
                System.getLogger("dev.blackmarlin.devices").log(System.Logger.Level.WARNING, "The new-device notice for account "
                    + account.id() + " failed; the sign-in went ahead: " + e.getMessage());
            }
        }
        prune(now);
    }

    // ------------------------------------------------------------------ DeviceContext

    /** The device of the request, for {@link DeviceContext}: the signed-in account's, or what the client declares. */
    public Device resolve(Context ctx) {
        String hash = keyHash(ctx);
        DeviceDetails declared = DeviceDetails.parse(ctx.header(DeviceDetails.HEADER).orElse(null));
        Optional<Principal> caller = Principal.current(ctx);
        Optional<StoredDevice> stored = hash == null || caller.isEmpty() ? Optional.empty() : store.find(caller.get().subject(), hash);
        if (stored.isEmpty()) {
            return declared.any() ? device(null, declared.name(), declared, false, false, false, null, null) : Device.NONE;
        }
        Instant now = clock.instant();
        StoredDevice d = stored.get();
        StoredDevice updated = d;
        if (declared.any() && !declared.over(d.details()).equals(d.details())) {
            updated = updated.withDetails(declared.over(d.details()));
        }
        if (d.lastSeen().plus(touchEvery).isBefore(now)) {
            updated = updated.seen(now);
        }
        if (updated != d) {
            store.update(updated);
        }
        return device(updated.id(), updated.name(), updated.details(), updated.firstSeen().plus(newFor).isAfter(now),
            updated.isTrusted(now), updated.signedOutAt() != null, updated.firstSeen(), updated.lastSeen());
    }

    /**
     * Keeps the device's last-seen time current: after each handler, marlin-devices reads the
     * device of signed-in requests at most once per {@code marlin.devices.touch-every} for each
     * account and device in this instance, so other requests cost a look in memory.
     */
    public void afterRequest(Context ctx) {
        DeviceContext devices = context;
        Optional<Principal> caller = Principal.current(ctx);
        Optional<String> key = ctx.header(KEY_HEADER);
        if (devices == null || caller.isEmpty() || key.isEmpty()) {
            return;
        }
        String seen = caller.get().subject() + "\n" + key.get().hashCode();
        Instant now = clock.instant();
        synchronized (touched) {
            Instant last = touched.get(seen);
            if (last != null && last.plus(touchEvery).isAfter(now)) {
                return;
            }
            touched.put(seen, now);
        }
        try {
            devices.current();
        } catch (RuntimeException e) {
            System.getLogger("dev.blackmarlin.devices").log(System.Logger.Level.WARNING, "A device's last-seen time wasn't updated: "
                + e.getMessage());
        }
    }

    private static Device device(String id, String name, DeviceDetails x, boolean isNew, boolean trusted, boolean signedOut,
                                 Instant firstSeen, Instant lastSeen) {
        return new Device(id, name, x.platform(), x.osVersion(), x.appVersion(), x.model(), x.manufacturer(), x.timezone(),
            x.language(), isNew, trusted, signedOut, x.emulator() == null ? Flag.UNKNOWN : Flag.declared(x.emulator()),
            x.rooted() == null ? Flag.UNKNOWN : Flag.declared(x.rooted()), firstSeen, lastSeen);
    }

    // ------------------------------------------------------------------ Dev UI

    /** What the Dev UI's Devices section shows: the settings and the latest devices of every account. */
    Map<String, Object> devStatus(int limit) {
        Instant now = clock.instant();
        List<Map<String, Object>> latest = new java.util.ArrayList<>();
        for (StoredDevice d : store.recent(limit)) {
            DeviceDetails x = d.details();
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", d.id());
            one.put("account", d.accountId());
            one.put("name", d.name());
            one.put("platform", x.platform());
            one.put("browser", x.browser());
            one.put("os", x.os());
            one.put("appVersion", x.appVersion());
            one.put("model", x.model());
            one.put("isNew", d.firstSeen().plus(newFor).isAfter(now));
            one.put("trustedUntil", d.isTrusted(now) ? d.trustedUntil() : null);
            one.put("signedOut", d.signedOutAt());
            one.put("firstSeen", d.firstSeen());
            one.put("lastSeen", d.lastSeen());
            latest.add(one);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("newDevice", policy.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-'));
        out.put("trustFor", trustFor.toString());
        out.put("newFor", newFor.toString());
        out.put("retention", retention.toString());
        NewDeviceNotice tell = notice;
        // By name: MailNotice needs marlin-mail, which the app may not have.
        out.put("notice", tell == null ? null
            : tell.getClass().getName().equals("dev.blackmarlin.devices.MailNotice") ? "email" : "your NewDeviceNotice");
        out.put("devices", latest);
        return out;
    }

    // ------------------------------------------------------------------ connected by DevicesFeature

    /** Connects what signing devices out needs, and where the device of a request goes. DevicesFeature calls it. */
    void connect(Accounts accounts, Sessions sessions, DeviceContext context) {
        this.accounts = accounts;
        this.sessions = sessions;
        this.context = context;
    }

    /** The new-device notice, unless the builder set one. */
    void noticeIfUnset(NewDeviceNotice fallback) {
        if (notice == null) {
            notice = fallback;
        }
    }

    // ------------------------------------------------------------------ helpers

    private void endSignIns(StoredDevice device) {
        Accounts a = accounts;
        Sessions s = sessions;
        for (DeviceStore.SignIn signIn : store.signIns(device.id())) {
            if (signIn.family() != null && a != null) {
                a.endSignIn(signIn.family());
            }
            if (signIn.sessionHash() != null && s != null) {
                s.end(signIn.sessionHash());
            }
        }
        store.unlinkAll(device.id());
    }

    private StoredDevice owned(String accountId, String deviceId) {
        return store.findById(deviceId == null ? "" : deviceId).filter(d -> d.accountId().equals(accountId))
            .orElseThrow(() -> HttpStatusException.notFound("You have no device " + deviceId + "."));
    }

    /** Deletes devices unseen for {@code marlin.devices.retention}, at most once a day. */
    private void prune(Instant now) {
        if (pruned.plus(Duration.ofDays(1)).isAfter(now)) {
            return;
        }
        pruned = now;
        try {
            store.deleteNotSeenSince(now.minus(retention));
        } catch (RuntimeException e) {
            System.getLogger("dev.blackmarlin.devices").log(System.Logger.Level.WARNING, "Old devices weren't deleted; the next"
                + " sign-in tomorrow tries again: " + e.getMessage());
        }
    }

    private String currentKeyHash() {
        return RequestScope.find().map(Devices::keyHash).orElse(null);
    }

    /** The hash of the request's device key, or null when it sends none or one that isn't a random key. */
    static String keyHash(Context ctx) {
        return ctx.header(KEY_HEADER).map(String::strip).filter(k -> KEY.matcher(k).matches()).map(ApiKeys::hash).orElse(null);
    }

    public static final class Builder {
        private final DeviceStore store;
        private Clock clock = Clock.systemUTC();
        private NewDevicePolicy policy = NewDevicePolicy.NOTIFY;
        private Duration trustFor = Duration.ofDays(30);
        private Duration newFor = Duration.ofDays(1);
        private Duration touchEvery = Duration.ofMinutes(5);
        private Duration retention = Duration.ofDays(90);
        private NewDeviceNotice notice;

        private Builder(DeviceStore store) {
            this.store = Objects.requireNonNull(store, "store");
        }

        /**
         * Reads {@code marlin.devices.new-device} (allow, notify, step-up or block; default notify),
         * {@code .trust-for} (P30D), {@code .new-for} (P1D), {@code .touch-every} (PT5M) and
         * {@code .retention} (P90D).
         */
        public Builder fromConfig(Config config) {
            config.get("marlin.devices.new-device").ifPresent(v -> policy(NewDevicePolicy.parse(v)));
            trustFor = config.getDuration("marlin.devices.trust-for", trustFor);
            newFor = config.getDuration("marlin.devices.new-for", newFor);
            touchEvery = config.getDuration("marlin.devices.touch-every", touchEvery);
            retention = config.getDuration("marlin.devices.retention", retention);
            return this;
        }

        public Builder policy(NewDevicePolicy policy) {
            this.policy = Objects.requireNonNull(policy);
            return this;
        }

        public Builder trustFor(Duration trustFor) {
            this.trustFor = trustFor;
            return this;
        }

        public Builder newFor(Duration newFor) {
            this.newFor = newFor;
            return this;
        }

        public Builder retention(Duration retention) {
            this.retention = retention;
            return this;
        }

        /** Tells owners about new devices some other way than marlin-mail, such as a push notification. */
        public Builder notice(NewDeviceNotice notice) {
            this.notice = notice;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock);
            return this;
        }

        public Devices build() {
            return new Devices(this);
        }
    }
}
