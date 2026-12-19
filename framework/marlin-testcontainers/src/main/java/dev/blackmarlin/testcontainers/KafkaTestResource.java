package dev.blackmarlin.testcontainers;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.testing.TestResource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts Kafka in a container for tests of apps that use marlin-kafka (those with
 * {@code marlin.kafka.bootstrap-servers} set), and points {@code marlin.kafka.bootstrap-servers} at
 * it. One container serves the whole test run. Settings, in {@code application-test.yml}:
 *
 * <pre>
 * marlin:
 *   test:
 *     kafka:
 *       enabled: true          # false to keep the configured brokers
 *       image: apache/kafka-native:4.4.0
 * </pre>
 */
public final class KafkaTestResource implements TestResource {

    /** The default image; override it with {@code marlin.test.kafka.image}. */
    public static final String DEFAULT_IMAGE = "apache/kafka-native:4.4.0";

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.testing");
    private static final Map<String, KafkaContainer> RUNNING = new ConcurrentHashMap<>();

    /** Called by {@code TestApp} through {@link java.util.ServiceLoader}. */
    public KafkaTestResource() {
    }

    @Override
    public Map<String, String> start(Config config) {
        if (config.get("marlin.kafka.bootstrap-servers").isEmpty() || !config.getBoolean("marlin.test.kafka.enabled", true)) {
            return Map.of();
        }
        KafkaContainer kafka = RUNNING.computeIfAbsent(config.getString("marlin.test.kafka.image", DEFAULT_IMAGE),
            KafkaTestResource::startContainer);
        return Map.of("marlin.kafka.bootstrap-servers", kafka.getBootstrapServers());
    }

    /** The brokers of the container started for {@code image}, starting it if needed: for tests that build Kafka by hand. */
    public static String bootstrapServers(String image) {
        return RUNNING.computeIfAbsent(image, KafkaTestResource::startContainer).getBootstrapServers();
    }

    @SuppressWarnings("resource")
    private static KafkaContainer startContainer(String image) {
        long start = System.nanoTime();
        DockerImageName name = DockerImageName.parse(image);
        if (name.getRepository().equals("apache/kafka-native")) {
            name = name.asCompatibleSubstituteFor("apache/kafka");
        }
        KafkaContainer kafka = new KafkaContainer(name)
            // New consumer groups start at once instead of waiting 3 s for more members.
            .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0");
        try {
            kafka.start();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Tests need Docker to run Kafka (marlin-testcontainers), but it didn't start: "
                + e.getMessage() + ". Start Docker, or set marlin.test.kafka.enabled: false in application-test.yml and point"
                + " marlin.kafka.bootstrap-servers at a broker.", e);
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(kafka::stop));
        LOG.log(System.Logger.Level.INFO, "Started Kafka for tests (" + image + ") in " + (System.nanoTime() - start) / 1_000_000 + " ms");
        return kafka;
    }
}
