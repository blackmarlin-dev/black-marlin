package dev.blackmarlin.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.cache.app.Product;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.redis.Redis;
import dev.blackmarlin.testcontainers.RedisTestResource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

/** Entries as JSON in Redis, in Docker. */
class RedisCacheStoreTest {

    @Test
    void entriesAreSharedReadBackAndCleared() {
        String url = new RedisTestResource()
            .start(Config.load(Path.of("build/no-config"), new String[] {"--marlin.redis.url=redis://placeholder:6379"},
                Map.of(), RedisCacheStoreTest.class.getClassLoader()))
            .get("marlin.redis.url");
        String prefix = "test-" + UUID.randomUUID() + ":";
        try (Redis one = Redis.builder().url(url).prefix(prefix).build(); Redis two = Redis.builder().url(url).prefix(prefix).build()) {
            CacheStore a = new RedisCacheStore(one);
            CacheStore b = new RedisCacheStore(two);
            TypeReference<List<Product>> type = new TypeReference<>() {};
            a.put("products", "[1]", List.of(new Product(1, "one")), Duration.ofMinutes(1), type);
            a.put("products", "[2]", List.of(new Product(2, "two")), Duration.ofMinutes(1), type);
            assertEquals(Optional.of(List.of(new Product(1, "one"))), b.get("products", "[1]", type), "another instance reads it");
            assertTrue(one.get("cache:products:[1]").orElseThrow().contains("\"name\":\"one\""));
            // Every instance gives an entry the same version, and storing another value changes it.
            String version = a.getVersioned("products", "[2]", type).orElseThrow().version();
            assertEquals(version, b.getVersioned("products", "[2]", type).orElseThrow().version());
            b.put("products", "[2]", List.of(new Product(2, "deux")), Duration.ofMinutes(1), type);
            assertTrue(!version.equals(a.getVersioned("products", "[2]", type).orElseThrow().version()), "a new value, a new version");

            b.evict("products", "[1]");
            assertEquals(Optional.empty(), a.get("products", "[1]", type));
            a.clear("products");
            assertEquals(Optional.empty(), b.get("products", "[2]", type));
        }
    }
}
