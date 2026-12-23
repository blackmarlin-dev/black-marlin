package dev.blackmarlin.cache;

import dev.blackmarlin.core.http.ETags;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import tools.jackson.core.type.TypeReference;

/**
 * One named cache, such as {@code products}. Generated subclasses of classes with {@link Cached}
 * methods call {@link #get}; get one yourself with {@code caches.cache(...)} only for code the
 * processor doesn't see.
 *
 * @param <T> what it holds
 */
public final class Cache<T> {

    /** Loads a value on a miss: the cached method itself. */
    @FunctionalInterface
    public interface Loader<R, X extends Throwable> {
        R run() throws X;
    }

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.cache");

    private final Caches owner;
    private final String name;
    private final String source;
    private final Duration ttl;
    private final boolean local;
    private final TypeReference<T> type;
    /** The cache's name in ETag versions: letters, digits, '.', '-' and '_'. */
    private final String versionName;
    // Bumped by every eviction, so a value loaded while one happened isn't stored.
    private final AtomicLong epoch = new AtomicLong();
    private final ConcurrentHashMap<String, CompletableFuture<Object>> loading = new ConcurrentHashMap<>();
    final LongAdder hits = new LongAdder();
    final LongAdder misses = new LongAdder();
    final LongAdder bypasses = new LongAdder();
    final LongAdder evictions = new LongAdder();

    Cache(Caches owner, String name, String source, Duration ttl, boolean local, TypeReference<T> type) {
        this.owner = owner;
        this.name = name;
        this.source = source;
        this.ttl = ttl;
        this.local = local;
        this.type = type;
        this.versionName = name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    public String name() {
        return name;
    }

    /** The method it caches, such as {@code Catalogue#product}. */
    public String source() {
        return source;
    }

    /** The annotation's ttl, or null to use the settings. */
    Duration annotatedTtl() {
        return ttl;
    }

    boolean local() {
        return local;
    }

    void evicted() {
        epoch.incrementAndGet();
        evictions.increment();
    }

    /**
     * The cached value for the key, or what {@code loader} returns, which is stored unless it's
     * null. One caller per key loads at a time; the others wait for its value.
     */
    public <X extends Throwable> T get(Object[] key, Loader<T, X> loader) throws X {
        return load(key, loader, Function.identity(), Function.identity());
    }

    /** {@link #get} for methods returning {@code Optional}: the value inside is cached, an empty one isn't. */
    public <X extends Throwable> Optional<T> getOptional(Object[] key, Loader<Optional<T>, X> loader) throws X {
        return load(key, loader, o -> o == null ? null : o.orElse(null), Optional::of);
    }

    @SuppressWarnings("unchecked")
    private <R, X extends Throwable> R load(Object[] key, Loader<R, X> loader, Function<R, T> toValue, Function<T, R> fromValue)
        throws X {
        Caches.Settings settings = owner.settings(this);
        if (settings == null) {
            bypasses.increment();
            return loader.run();
        }
        String k = owner.key(key);
        CacheStore store = settings.store();
        try {
            Optional<CacheStore.Versioned<T>> hit = store.getVersioned(name, k, type);
            if (hit.isPresent()) {
                hits.increment();
                T value = hit.get().value();
                if (hit.get().version() != null) {
                    // A route answering with exactly this value sends the version as its ETag.
                    ETags.offer(value, versionName + "." + hit.get().version());
                }
                return fromValue.apply(value);
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Cache " + name + " couldn't be read, so the value is loaded: " + e.getMessage());
            bypasses.increment();
            return loader.run();
        }
        misses.increment();
        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> other = loading.putIfAbsent(k, mine);
        if (other != null) {
            try {
                Object value = other.get();
                if (value != null) {
                    return fromValue.apply((T) value);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                // the other load failed: try ourselves
            }
            return loader.run();
        }
        long seen = epoch.get();
        try {
            R result = loader.run();
            T value = toValue.apply(result);
            if (value != null && epoch.get() == seen) {
                try {
                    store.put(name, k, value, settings.ttl(), type);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "Cache " + name + " couldn't store a value: " + e.getMessage());
                }
            }
            mine.complete(value);
            return result;
        } catch (Throwable t) {
            mine.complete(null);
            throw t;
        } finally {
            loading.remove(k, mine);
        }
    }
}
