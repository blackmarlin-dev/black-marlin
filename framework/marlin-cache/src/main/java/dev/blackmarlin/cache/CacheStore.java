package dev.blackmarlin.cache;

import tools.jackson.core.type.TypeReference;
import java.time.Duration;
import java.util.Optional;

/** Where a cache keeps its entries: {@link InMemoryCacheStore}, or {@link RedisCacheStore} shared by every instance. */
public interface CacheStore {

    <T> Optional<T> get(String cache, String key, TypeReference<T> type);

    <T> void put(String cache, String key, T value, Duration ttl, TypeReference<T> type);

    void evict(String cache, String key);

    void clear(String cache);
}
