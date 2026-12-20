package dev.blackmarlin.client;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * The instances a client spreads its calls over: round-robin, skipping one that failed for a
 * while, from a list that's refreshed when a resolver gives it. HTTP clients use it, and so do
 * marlin-grpc's channels.
 */
public final class Instances {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.client");
    public static final Duration EJECT_FOR = Duration.ofSeconds(30);
    static final Duration REFRESH = Duration.ofSeconds(30);
    /** How soon to ask again when the resolver knew no instances, such as while a service starts. */
    static final Duration EMPTY_REFRESH = Duration.ofSeconds(1);

    private final String service;
    private final ServiceResolver resolver;
    private final Duration refresh;
    private final Duration ejectFor;
    private final LongSupplier clock;
    private final AtomicInteger next = new AtomicInteger();
    private final Map<URI, Long> ejectedUntil = new ConcurrentHashMap<>();
    private volatile List<URI> current = List.of();
    private volatile long refreshedAt;
    private volatile boolean warned;

    Instances(String service, ServiceResolver resolver, Duration refresh, Duration ejectFor, LongSupplier clock) {
        this.service = service;
        this.resolver = resolver;
        this.refresh = refresh;
        this.ejectFor = ejectFor;
        this.clock = clock;
    }

    /** The instances {@code resolver} gives for {@code service}, asked again every 30s. */
    public static Instances resolved(String service, ServiceResolver resolver) {
        return new Instances(service, resolver, REFRESH, EJECT_FOR, System::nanoTime);
    }

    /** A fixed list that's never asked again. */
    public static Instances fixed(String service, List<URI> urls, Duration ejectFor) {
        Instances instances = new Instances(service, null, null, ejectFor, System::nanoTime);
        instances.current = List.copyOf(urls);
        return instances;
    }

    /** The service's name, or the client's when its instances are listed. */
    public String service() {
        return service;
    }

    /** The instance for the next attempt: not ejected and not yet tried, if there's one. */
    public URI pick(Collection<URI> tried) {
        List<URI> list = list();
        if (list.isEmpty()) {
            throw new IllegalStateException("No instances of " + service + " are known" + (resolver == null ? ""
                : ": the resolver returned none. Check that " + service + " is running and registered") + ".");
        }
        long now = clock.getAsLong();
        int start = Math.floorMod(next.getAndIncrement(), list.size());
        // The first instance in turn that's neither skipped nor tried; failing that, one not yet
        // tried that's back soonest, then any that's back soonest: calls never stop for lack of one.
        URI best = null;
        long bestBack = 0;
        boolean bestUntried = false;
        for (int i = 0; i < list.size(); i++) {
            URI candidate = list.get((start + i) % list.size());
            Long until = ejectedUntil.get(candidate);
            boolean ejected = until != null && until - now > 0;
            boolean untried = !tried.contains(candidate);
            if (!ejected && untried) {
                return candidate;
            }
            long back = ejected ? until : now;
            if (best == null || untried && !bestUntried || untried == bestUntried && back - bestBack < 0) {
                best = candidate;
                bestBack = back;
                bestUntried = untried;
            }
        }
        return best;
    }

    /** Skips {@code instance} for a while after it refused, timed out or answered 502-504. */
    public void eject(URI instance) {
        if (current.size() > 1) {
            ejectedUntil.put(instance, clock.getAsLong() + ejectFor.toNanos());
        }
    }

    /** The instances known now, asking the resolver again when it's time. */
    public List<URI> list() {
        if (resolver != null && due(clock.getAsLong())) {
            refreshNow();
        }
        return current;
    }

    private boolean due(long now) {
        long every = current.isEmpty() ? Math.min(refresh.toNanos(), EMPTY_REFRESH.toNanos()) : refresh.toNanos();
        return refreshedAt == 0 || now - refreshedAt >= every;
    }

    private synchronized void refreshNow() {
        long now = clock.getAsLong();
        if (!due(now)) {
            return;
        }
        try {
            List<URI> found = List.copyOf(resolver.instances(service));
            current = found;
            ejectedUntil.keySet().retainAll(found);
            warned = false;
        } catch (RuntimeException e) {
            if (!warned) {
                LOG.log(System.Logger.Level.WARNING, "Couldn't look up the instances of " + service + ": " + e.getMessage()
                    + (current.isEmpty() ? "" : ". Calls keep using the " + current.size() + " known before."));
                warned = true;
            }
            if (current.isEmpty()) {
                refreshedAt = now;
                throw new IllegalStateException("Couldn't look up the instances of " + service + ": " + e.getMessage(), e);
            }
        }
        refreshedAt = now;
    }

    // ---------------------------------------------------------------- from config

    /**
     * The instances of the service a client names in {@code marlin.clients.<client>.service}: a list
     * in {@code marlin.discovery.services.<service>}, a resolver from a {@link ServiceResolver.Factory},
     * or Kubernetes DNS.
     */
    public static Instances fromConfig(Config config, String client, String service) {
        return fromConfig(config, client, service, System.getenv());
    }

    static Instances fromConfig(Config config, String client, String service, Map<String, String> env) {
        Duration ejectFor = config.getDuration("marlin.discovery.eject-for", EJECT_FOR);
        Duration refresh = config.getDuration("marlin.discovery.refresh", REFRESH);
        List<String> listed = config.getList("marlin.discovery.services." + service);
        if (!listed.isEmpty()) {
            return fixed(service, urls(listed, "marlin.discovery.services." + service), ejectFor);
        }
        List<ServiceResolver> found = new ArrayList<>();
        for (ServiceResolver.Factory factory : ServiceLoader.load(ServiceResolver.Factory.class, Instances.class.getClassLoader())) {
            factory.create(config).ifPresent(found::add);
        }
        if (found.size() > 1) {
            throw new ConfigException("The " + client + " client's service " + service + " could be looked up by "
                + found.size() + " resolvers on the classpath. Keep one discovery module, or list the instances in"
                + " marlin.discovery.services." + service + ".");
        }
        if (found.size() == 1) {
            return new Instances(service, found.getFirst(), refresh, ejectFor, System::nanoTime);
        }
        if (env.containsKey("KUBERNETES_SERVICE_HOST")) {
            // The Service marlin add kubernetes writes is named after the app and listens on 80; the cluster balances.
            String host = service + config.get("marlin.discovery.kubernetes.namespace").map(ns -> "." + ns).orElse("");
            String port = config.get("marlin.discovery.kubernetes.port").map(p -> ":" + p).orElse("");
            return fixed(service, List.of(URI.create("http://" + host + port)), ejectFor);
        }
        throw new ConfigException("The " + client + " client calls the service " + service + ", but nothing says where it runs."
            + " List its addresses in marlin.discovery.services." + service + " (such as `[http://localhost:8081]`), add a"
            + " discovery module such as marlin-consul, or run in Kubernetes, where " + service + " is the Service's name.");
    }

    /** {@code values} as http(s) URLs; {@code key} names the setting in the error. */
    public static List<URI> urls(List<String> values, String key) {
        List<URI> out = new ArrayList<>();
        for (String value : values) {
            URI uri;
            try {
                uri = URI.create(value.strip());
            } catch (IllegalArgumentException e) {
                throw new ConfigException(key + " has " + value + ", which isn't a URL. Use one such as http://10.0.0.5:8080.");
            }
            if (uri.getScheme() == null || uri.getHost() == null || !uri.getScheme().startsWith("http")) {
                throw new ConfigException(key + " has " + value + ", which isn't an http(s) URL. Use one such as http://10.0.0.5:8080.");
            }
            out.add(uri);
        }
        return out;
    }
}
