package dev.blackmarlin.cache;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigChange;
import dev.blackmarlin.core.http.LiveChanges;
import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Broadcast;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.tx.Transactions;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import tools.jackson.core.type.TypeReference;

/**
 * The app's caches. Classes with {@link Cached} methods use it through their generated subclass;
 * inject it to evict or clear from other code:
 *
 * <pre>{@code
 * caches.evict("products", id);
 * caches.clear("products");
 * }</pre>
 *
 * Settings: {@code marlin.cache.store} (memory or redis), {@code ttl}, {@code max-entries} and
 * {@code enabled}, and the same per cache under {@code marlin.caches.<name>}. They're read again
 * when config reloads.
 */
public final class Caches implements Broadcast.Subscriber, dev.blackmarlin.core.metrics.MetricsSource {

    /** A cache's hits and misses since the app started. */
    public record Stats(String name, String source, String store, Duration ttl, long hits, long misses, long bypasses,
                        long evictions) {
    }

    /** Where a cache keeps entries now, and for how long. */
    record Settings(CacheStore store, String storeName, Duration ttl) {
    }

    private static final String CHANNEL = "marlin.cache";
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(10);
    private static final int MAX_KEY = 200;

    private final Map<String, Cache<?>> caches = new ConcurrentHashMap<>();
    private final InMemoryCacheStore memory;
    private volatile Config config;
    private volatile Map<String, Settings> settings = Map.of();
    private volatile boolean enabled;
    private volatile Supplier<CacheStore> shared;
    private volatile CacheStore sharedStore;
    private volatile List<Transactions> transactions = List.of();
    private volatile DataScope scope;
    private volatile Broadcast broadcast;

    Caches() {
        this.memory = new InMemoryCacheStore(this::maxEntries, Clock.systemUTC());
    }

    /** The app's caches, created on first use. */
    public static Caches of(Container container) {
        synchronized (container) {
            return container.find(Caches.class).orElseGet(() -> {
                Caches caches = new Caches();
                container.register(Caches.class, caches);
                return caches;
            });
        }
    }

    /**
     * The cache named {@code name}, created on first use.
     *
     * @param source where it's declared, such as {@code Catalogue#product}
     * @param ttl    an ISO-8601 duration, or empty for the settings
     * @param local  keep it in this process's memory whatever {@code marlin.cache.store} says
     */
    @SuppressWarnings("unchecked")
    public synchronized <T> Cache<T> cache(String name, String source, String ttl, boolean local, TypeReference<T> type) {
        Cache<?> existing = caches.get(name);
        if (existing != null) {
            if (!existing.source().equals(source)) {
                throw new IllegalStateException("Two methods cache into " + name + ": " + existing.source() + " and " + source
                    + ". Give one another cache name.");
            }
            return (Cache<T>) existing;
        }
        Cache<T> cache = new Cache<>(this, name, source, ttl == null || ttl.isBlank() ? null : Duration.parse(ttl), local, type);
        caches.put(name, cache);
        if (config != null) {
            settings = resolve(config);
        }
        return cache;
    }

    /** The caches by name. */
    public Map<String, Cache<?>> all() {
        return Map.copyOf(caches);
    }

    /**
     * Evicts the entry for {@code key} (the cache's key parameters, in order) on every instance,
     * once the current transaction commits, or now when none is open.
     */
    public void evict(String name, Object... key) {
        Cache<?> cache = require(name);
        String k = key(key);
        afterCommit(() -> {
            Settings s = settings.get(name);
            try {
                (s == null ? memory : s.store()).evict(name, k);
            } catch (RuntimeException e) {
                System.getLogger("dev.blackmarlin.cache").log(System.Logger.Level.WARNING, "Cache " + name
                    + " couldn't evict an entry; it expires after its ttl: " + e.getMessage());
            }
            dropLocally(cache, k);
            publish(name + "\n" + k);
            tellClients(name);
        });
    }

    /** Empties the cache on every instance, once the current transaction commits. */
    public void clear(String name) {
        Cache<?> cache = require(name);
        afterCommit(() -> {
            Settings s = settings.get(name);
            try {
                (s == null ? memory : s.store()).clear(name);
            } catch (RuntimeException e) {
                System.getLogger("dev.blackmarlin.cache").log(System.Logger.Level.WARNING, "Cache " + name
                    + " couldn't be cleared: " + e.getMessage());
            }
            dropLocally(cache, null);
            publish(name + "\n");
            tellClients(name);
        });
    }

    /** Empties every cache, such as between tests. */
    public void clearAll() {
        caches.keySet().forEach(this::clear);
    }

    @Override
    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        for (Cache<?> c : new java.util.TreeMap<>(caches).values()) {
            metrics.counter("cache.gets", "Cache lookups, by result", c.hits::sum, "cache", c.name(), "result", "hit");
            metrics.counter("cache.gets", "Cache lookups, by result", c.misses::sum, "cache", c.name(), "result", "miss");
            metrics.counter("cache.gets", "Cache lookups, by result", c.bypasses::sum, "cache", c.name(), "result", "bypass");
            metrics.counter("cache.evictions", "Entries evicted, or whole caches cleared", c.evictions::sum, "cache", c.name());
        }
    }

    /** Each cache's hits, misses and evictions since the app started. */
    public List<Stats> stats() {
        return caches.values().stream().sorted(java.util.Comparator.comparing(Cache::name)).map(c -> {
            Settings s = settings.get(c.name());
            return new Stats(c.name(), c.source(), s == null ? "off" : s.storeName(), s == null ? null : s.ttl(),
                c.hits.sum(), c.misses.sum(), c.bypasses.sum(), c.evictions.sum());
        }).toList();
    }

    // ------------------------------------------------------------------ used by Cache

    /** Where the cache reads and writes now, or null to call the method directly. */
    Settings settings(Cache<?> cache) {
        if (!enabled) {
            return null;
        }
        for (Transactions tx : transactions) {
            if (tx.active()) {
                return null;        // uncommitted data must not be cached, and the work must see its own writes
            }
        }
        return settings.get(cache.name());
    }

    /** The stored key: the scope (such as the tenant) and the parameters as JSON, hashed when long. */
    String key(Object[] parts) {
        DataScope s = scope;
        String scoped = s == null ? null : s.dataScope();
        String json = Json.write(Arrays.asList(parts));
        String key = scoped == null ? json : scoped + "|" + json;
        if (key.length() <= MAX_KEY) {
            return key;
        }
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ started by CacheFeature

    /**
     * Applies the settings and what the app provides: the shared store, transactions and the
     * data scope. Until then, cached methods run directly.
     */
    void start(Config config, Supplier<CacheStore> shared, List<Transactions> transactions, DataScope scope) {
        this.shared = shared;
        this.transactions = List.copyOf(transactions);
        this.scope = scope;
        this.settings = resolve(config);
        this.enabled = config.getBoolean("marlin.cache.enabled", true);
        this.config = config;
        config.watch(List.of("marlin.cache.*", "marlin.caches.*"), new ConfigChange() {
            private Map<String, Settings> next;

            @Override
            public void check(Config fresh) {
                next = resolve(fresh);
            }

            @Override
            public void apply(Config fresh) {
                Caches.this.config = fresh;
                settings = next;
                enabled = fresh.getBoolean("marlin.cache.enabled", true);
                memory.clearAll();          // the ttl or store may have changed
            }
        });
    }

    private Map<String, Settings> resolve(Config config) {
        Map<String, Settings> out = new LinkedHashMap<>();
        Duration fallback = config.getDuration("marlin.cache.ttl", DEFAULT_TTL);
        String defaultStore = config.getString("marlin.cache.store", "memory").strip().toLowerCase(Locale.ROOT);
        for (Cache<?> cache : new java.util.TreeMap<>(caches).values()) {
            String p = "marlin.caches." + cache.name() + ".";
            if (!config.getBoolean(p + "enabled", true)) {
                continue;
            }
            Duration ttl = config.getDuration(p + "ttl", cache.annotatedTtl() != null ? cache.annotatedTtl() : fallback);
            if (ttl.isNegative() || ttl.isZero()) {
                throw new IllegalStateException(p + "ttl is " + ttl + ". Use a positive duration such as PT10M, or set "
                    + p + "enabled: false to turn the cache off.");
            }
            String storeName = cache.local() ? "memory" : config.getString(p + "store", defaultStore).strip().toLowerCase(Locale.ROOT);
            CacheStore store = switch (storeName) {
                case "memory" -> memory;
                case "redis" -> shared(cache.name());
                default -> throw new IllegalStateException("The store of cache " + cache.name() + " is '" + storeName
                    + "'. Use memory or redis (marlin.cache.store, or " + p + "store).");
            };
            out.put(cache.name(), new Settings(store, storeName, ttl));
        }
        return Map.copyOf(out);
    }

    private CacheStore shared(String cache) {
        if (sharedStore == null) {
            CacheStore found = shared == null ? null : shared.get();
            if (found == null) {
                throw new IllegalStateException("Cache " + cache + " is kept in redis, but no Redis is provided. Run `marlin add"
                    + " redis`, or set marlin.cache.store (or marlin.caches." + cache + ".store) to memory.");
            }
            sharedStore = found;
        }
        return sharedStore;
    }

    private int maxEntries(String cache) {
        Config c = config;
        if (c == null) {
            return 10_000;
        }
        return c.getInt("marlin.caches." + cache + ".max-entries", c.getInt("marlin.cache.max-entries", 10_000));
    }

    // ------------------------------------------------------------------ evictions on every instance

    @Override
    public void connect(Broadcast broadcast) {
        this.broadcast = broadcast;
        broadcast.subscribe(CHANNEL, new Broadcast.Listener() {
            @Override
            public void onMessage(String message) {
                // origin \n name \n key (empty key: the whole cache)
                int first = message.indexOf('\n');
                int second = first < 0 ? -1 : message.indexOf('\n', first + 1);
                if (second < 0 || message.substring(0, first).equals(origin)) {
                    return;         // malformed, or this instance's own eviction, already done
                }
                Cache<?> cache = caches.get(message.substring(first + 1, second));
                if (cache != null) {
                    String key = message.substring(second + 1);
                    dropLocally(cache, key.isEmpty() ? null : key);
                }
            }

            @Override
            public void onGap() {
                // Evictions may have been missed: nothing in memory can be trusted.
                caches.values().forEach(c -> dropLocally(c, null));
            }
        });
    }

    private void dropLocally(Cache<?> cache, String key) {
        cache.evicted();
        if (key == null) {
            memory.clear(cache.name());
        } else {
            memory.evict(cache.name(), key);
        }
    }

    private void publish(String message) {
        Broadcast b = broadcast;
        if (b == null) {
            return;
        }
        try {
            b.publish(CHANNEL, origin + "\n" + message);
        } catch (RuntimeException e) {
            System.getLogger("dev.blackmarlin.cache").log(System.Logger.Level.WARNING, "Other instances weren't told of a"
                + " cache eviction; their copies expire after the cache's ttl: " + e.getMessage());
        }
    }

    /** Clients' caches refetch the queries that read the cache's name as a tag (ADR 0043), when live changes are on. */
    private void tellClients(String name) {
        LiveChanges changes = live;
        if (changes == null) {
            return;
        }
        try {
            changes.publish(name);
        } catch (RuntimeException e) {
            System.getLogger("dev.blackmarlin.cache").log(System.Logger.Level.WARNING, "Clients weren't told cache " + name
                + " changed; they refresh on their own schedule: " + e.getMessage());
        }
    }

    /** Where evictions are sent to clients; CacheFeature sets the app's. */
    void live(LiveChanges changes) {
        this.live = changes;
    }

    private void afterCommit(Runnable action) {
        List<Transactions> open = transactions.stream().filter(Transactions::active).toList();
        if (open.isEmpty()) {
            action.run();
        } else {
            open.forEach(tx -> tx.afterCommit(action));
        }
    }

    private volatile LiveChanges live;

    /** Tells this instance's evictions apart from others' on the channel. */
    private final String origin = java.util.UUID.randomUUID().toString();

    private Cache<?> require(String name) {
        return Optional.ofNullable(caches.get(name)).orElseThrow(() -> new IllegalArgumentException("There's no cache named "
            + name + ". Caches are named by @Cached(\"...\") on the method that fills them"
            + (caches.isEmpty() ? "." : "; this app has " + String.join(", ", new java.util.TreeSet<>(caches.keySet())) + ".")));
    }
}
