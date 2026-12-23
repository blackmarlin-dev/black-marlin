package dev.blackmarlin.cache;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;
import tools.jackson.core.type.TypeReference;

/**
 * Entries in this process's memory, up to a number per cache; the least recently used go first.
 * Values aren't copied: cache records and immutable collections, which nobody can change.
 */
public final class InMemoryCacheStore implements CacheStore {

    private record Entry(Object value, Instant expiresAt, String version) {
    }

    // Versions are unique to this store: a random part, then a count of the values stored.
    private final String versions = Long.toString(new java.security.SecureRandom().nextLong() & Long.MAX_VALUE, 36) + ".";
    private final java.util.concurrent.atomic.AtomicLong stored = new java.util.concurrent.atomic.AtomicLong();

    private final Map<String, LinkedHashMap<String, Entry>> caches = new ConcurrentHashMap<>();
    private final ToIntFunction<String> maxEntries;
    private final Clock clock;

    /** A store that keeps up to {@code maxEntries.applyAsInt(cache)} entries per cache. */
    public InMemoryCacheStore(ToIntFunction<String> maxEntries, Clock clock) {
        this.maxEntries = maxEntries;
        this.clock = clock;
    }

    /** Up to 10,000 entries per cache. */
    public InMemoryCacheStore() {
        this(cache -> 10_000, Clock.systemUTC());
    }

    @Override
    public <T> Optional<T> get(String cache, String key, TypeReference<T> type) {
        return getVersioned(cache, key, type).map(Versioned::value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> Optional<Versioned<T>> getVersioned(String cache, String key, TypeReference<T> type) {
        LinkedHashMap<String, Entry> entries = caches.get(cache);
        if (entries == null) {
            return Optional.empty();
        }
        synchronized (entries) {
            Entry entry = entries.get(key);
            if (entry == null) {
                return Optional.empty();
            }
            if (!clock.instant().isBefore(entry.expiresAt())) {
                entries.remove(key);
                return Optional.empty();
            }
            return Optional.of(new Versioned<>((T) entry.value(), entry.version()));
        }
    }

    @Override
    public <T> void put(String cache, String key, T value, Duration ttl, TypeReference<T> type) {
        int max = Math.max(1, maxEntries.applyAsInt(cache));
        LinkedHashMap<String, Entry> entries = caches.computeIfAbsent(cache, c -> new LinkedHashMap<>(16, 0.75f, true));
        synchronized (entries) {
            entries.put(key, new Entry(value, clock.instant().plus(ttl), versions + Long.toString(stored.incrementAndGet(), 36)));
            var oldest = entries.entrySet().iterator();
            while (entries.size() > max && oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }
    }

    @Override
    public void evict(String cache, String key) {
        LinkedHashMap<String, Entry> entries = caches.get(cache);
        if (entries != null) {
            synchronized (entries) {
                entries.remove(key);
            }
        }
    }

    @Override
    public void clear(String cache) {
        LinkedHashMap<String, Entry> entries = caches.get(cache);
        if (entries != null) {
            synchronized (entries) {
                entries.clear();
            }
        }
    }

    /** Empties every cache. */
    public void clearAll() {
        caches.keySet().forEach(this::clear);
    }

    /** How many entries a cache holds now, expired ones included until they're read. */
    public int size(String cache) {
        LinkedHashMap<String, Entry> entries = caches.get(cache);
        if (entries == null) {
            return 0;
        }
        synchronized (entries) {
            return entries.size();
        }
    }
}
