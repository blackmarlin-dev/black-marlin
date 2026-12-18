package dev.blackmarlin.testcontainers;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.testing.TestResource;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts an S3-compatible server (RustFS) in a container for tests of apps with an S3 storage
 * (marlin-storage, with {@code marlin.storage.<name>.type: s3}), creates each storage's bucket in
 * it, and points the storage at it. One container serves the whole test run. Settings, in
 * {@code application-test.yml}:
 *
 * <pre>
 * marlin:
 *   test:
 *     storage:
 *       enabled: true          # false to keep the configured endpoint
 *       image: rustfs/rustfs:1.0.7
 * </pre>
 */
public final class S3TestResource implements TestResource {

    /** The image used unless {@code marlin.test.storage.image} names another. */
    public static final String DEFAULT_IMAGE = "rustfs/rustfs:1.0.7";

    static final String ACCESS_KEY = "marlin-test";
    static final String SECRET_KEY = "marlin-test-secret";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.testing");
    private static final Map<String, GenericContainer<?>> RUNNING = new ConcurrentHashMap<>();

    /** Created by the test runner. */
    public S3TestResource() {
    }

    @Override
    public Map<String, String> start(Config config) {
        if (!config.getBoolean("marlin.test.storage.enabled", true)) {
            return Map.of();
        }
        Map<String, String> buckets = new LinkedHashMap<>();
        config.describe().forEach((key, value) -> {
            if (key.startsWith("marlin.storage.") && key.endsWith(".type") && "s3".equals(value)) {
                String name = key.substring("marlin.storage.".length(), key.length() - ".type".length());
                buckets.put(name, config.getString("marlin.storage." + name + ".bucket", name));
            }
        });
        if (buckets.isEmpty()) {
            return Map.of();
        }
        GenericContainer<?> server = RUNNING.computeIfAbsent(config.getString("marlin.test.storage.image", DEFAULT_IMAGE),
            S3TestResource::startContainer);
        String endpoint = "http://" + server.getHost() + ":" + server.getMappedPort(9000);
        Map<String, String> out = new LinkedHashMap<>();
        buckets.forEach((name, bucket) -> {
            S3Buckets.create(endpoint, ACCESS_KEY, SECRET_KEY, bucket);
            String prefix = "marlin.storage." + name + ".";
            out.put(prefix + "endpoint", endpoint);
            out.put(prefix + "bucket", bucket);
            out.put(prefix + "region", "us-east-1");
            out.put(prefix + "path-style", "true");
            out.put(prefix + "access-key", ACCESS_KEY);
            out.put(prefix + "secret-key", SECRET_KEY);
        });
        return out;
    }

    /**
     * The S3 endpoint of the server for this test run, started on first use, with {@code bucket}
     * created in it. Its credentials are {@link #accessKey()} and {@link #secretKey()}.
     *
     * @param bucket the bucket to create when missing
     * @return the endpoint, such as {@code http://localhost:55012}
     */
    public static String endpoint(String bucket) {
        GenericContainer<?> server = RUNNING.computeIfAbsent(DEFAULT_IMAGE, S3TestResource::startContainer);
        String endpoint = "http://" + server.getHost() + ":" + server.getMappedPort(9000);
        S3Buckets.create(endpoint, ACCESS_KEY, SECRET_KEY, bucket);
        return endpoint;
    }

    /** The access key of the test server. */
    public static String accessKey() {
        return ACCESS_KEY;
    }

    /** The secret key of the test server. */
    public static String secretKey() {
        return SECRET_KEY;
    }

    @SuppressWarnings("resource")
    private static GenericContainer<?> startContainer(String image) {
        long start = System.nanoTime();
        GenericContainer<?> server = new GenericContainer<>(DockerImageName.parse(image))
            .withEnv("RUSTFS_ACCESS_KEY", ACCESS_KEY)
            .withEnv("RUSTFS_SECRET_KEY", SECRET_KEY)
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/health").forPort(9000));
        try {
            server.start();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Tests need Docker to run an S3 server for the S3 storage (marlin-testcontainers), but it didn't"
                + " start: " + e.getMessage() + ". Start Docker, or set marlin.test.storage.enabled: false in application-test.yml"
                + " and point the storage's endpoint at an S3 service.", e);
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(server::stop));
        LOG.log(System.Logger.Level.INFO, "Started an S3 server for tests (" + image + ") in "
            + (System.nanoTime() - start) / 1_000_000 + " ms");
        return server;
    }
}
