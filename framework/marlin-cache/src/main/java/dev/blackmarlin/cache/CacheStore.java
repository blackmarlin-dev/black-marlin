package dev.blackmarlin.cache;

import tools.jackson.core.type.TypeReference;
import java.time.Duration;
import java.util.Optional;

/** Where a cache keeps its entries: {@link InMemoryCacheStore}, or {@link RedisCacheStore} shared by every instance. */
public interface CacheStore {

    <T> Optional<T> get(String cache, String key, TypeReference<T> type);

    /** A value with a version that changes whenever the value is stored again. */
    record Versioned<T>(T value, String version) {
    }

    /**
     * The entry with its version, for ETags: a route answering with a cached value sends the
     * version, and a client that has it gets a 304. The version is letters, digits, {@code .},
     * {@code -} and {@code _}; stores that keep none give {@code null}.
     */
    default <T> Optional<Versioned<T>> getVersioned(String cache, String key, TypeReference<T> type) {
        return get(cache, key, type).map(value -> new Versioned<>(value, null));
    }

    <T> void put(String cache, String key, T value, Duration ttl, TypeReference<T> type);

    void evict(String cache, String key);

    void clear(String cache);
}
