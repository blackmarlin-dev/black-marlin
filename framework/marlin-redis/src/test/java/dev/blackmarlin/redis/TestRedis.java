package dev.blackmarlin.redis;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.testcontainers.RedisTestResource;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/** One Redis in Docker for the test run, and clients with their own key prefix so tests don't meet. */
final class TestRedis {

    private static final String URL = new RedisTestResource()
        .start(Config.load(Path.of("build/no-config-here"), new String[] {"--marlin.redis.url=redis://placeholder:6379"},
            Map.of(), TestRedis.class.getClassLoader()))
        .get("marlin.redis.url");

    private TestRedis() {
    }

    static String url() {
        return URL;
    }

    /** A client with a fresh prefix. */
    static Redis client() {
        return client("test-" + UUID.randomUUID() + ":");
    }

    static Redis client(String prefix) {
        return Redis.builder().url(URL).prefix(prefix).build();
    }
}
