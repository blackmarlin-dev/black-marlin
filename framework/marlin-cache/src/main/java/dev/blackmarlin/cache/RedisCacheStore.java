package dev.blackmarlin.cache;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.redis.Redis;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;
import tools.jackson.core.type.TypeReference;

/**
 * Entries as JSON in Redis, shared by every instance, under {@code <prefix>cache:<name>:<key>}
 * with the cache's ttl. Clearing a cache scans its keys, so it takes longer the bigger it is.
 */
public final class RedisCacheStore implements CacheStore {

    private final Redis redis;

    public RedisCacheStore(Redis redis) {
        this.redis = redis;
    }

    private static String key(String cache, String key) {
        return "cache:" + cache + ":" + key;
    }

    @Override
    public <T> Optional<T> get(String cache, String key, TypeReference<T> type) {
        return redis.get(key(cache, key)).map(json -> Json.read(json, type));
    }

    /** The version is a hash of the stored JSON, so every instance gives the same one. */
    @Override
    public <T> Optional<Versioned<T>> getVersioned(String cache, String key, TypeReference<T> type) {
        return redis.get(key(cache, key)).map(json -> new Versioned<>(Json.read(json, type), dev.blackmarlin.core.http.ETags.versionOf(json)));
    }

    @Override
    public <T> void put(String cache, String key, T value, Duration ttl, TypeReference<T> type) {
        redis.set(key(cache, key), Json.write(value), ttl);
    }

    @Override
    public void evict(String cache, String key) {
        redis.delete(key(cache, key));
    }

    @Override
    public void clear(String cache) {
        String pattern = redis.key("cache:" + cache + ":") + "*";
        ScanParams params = new ScanParams().match(pattern).count(500);
        String cursor = ScanParams.SCAN_POINTER_START;
        do {
            ScanResult<String> page = redis.jedis().scan(cursor, params);
            List<String> keys = page.getResult();
            if (!keys.isEmpty()) {
                redis.jedis().unlink(keys.toArray(String[]::new));
            }
            cursor = page.getCursor();
        } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
    }
}
