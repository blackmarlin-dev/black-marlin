package dev.blackmarlin.testcontainers;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.testing.TestResource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts Redis in a container for tests of apps that use marlin-redis (those with
 * {@code marlin.redis.url} set), and points {@code marlin.redis.url} at it. One container serves
 * the whole test run. Settings, in {@code application-test.yml}:
 *
 * <pre>
 * marlin:
 *   test:
 *     redis:
 *       enabled: true          # false to keep the configured URL
 *       image: redis:8-alpine
 * </pre>
 */
public final class RedisTestResource implements TestResource {

    /** The default image; override it with {@code marlin.test.redis.image}. */
    public static final String DEFAULT_IMAGE = "redis:8-alpine";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.testing");
    private static final Map<String, GenericContainer<?>> RUNNING = new ConcurrentHashMap<>();

    /** Called by {@code TestApp} through {@link java.util.ServiceLoader}. */
    public RedisTestResource() {
    }

    @Override
    public Map<String, String> start(Config config) {
        if (config.get("marlin.redis.url").isEmpty() || !config.getBoolean("marlin.test.redis.enabled", true)) {
            return Map.of();
        }
        GenericContainer<?> redis = RUNNING.computeIfAbsent(config.getString("marlin.test.redis.image", DEFAULT_IMAGE),
            RedisTestResource::startContainer);
        return Map.of("marlin.redis.url", "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379));
    }

    @SuppressWarnings("resource")
    private static GenericContainer<?> startContainer(String image) {
        long start = System.nanoTime();
        GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse(image)).withExposedPorts(6379);
        try {
            redis.start();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Tests need Docker to run Redis (marlin-testcontainers), but it didn't start: "
                + e.getMessage() + ". Start Docker, or set marlin.test.redis.enabled: false in application-test.yml and"
                + " point marlin.redis.url at a Redis.", e);
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(redis::stop));
        LOG.log(System.Logger.Level.INFO, "Started Redis for tests (" + image + ") in "
            + (System.nanoTime() - start) / 1_000_000 + " ms");
        return redis;
    }
}
