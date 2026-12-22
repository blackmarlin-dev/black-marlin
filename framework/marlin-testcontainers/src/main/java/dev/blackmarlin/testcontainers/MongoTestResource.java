package dev.blackmarlin.testcontainers;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.testing.TestResource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** Starts one MongoDB replica set for the test JVM and points Mongo at it. */
public final class MongoTestResource implements TestResource {
    public static final String DEFAULT_IMAGE = "mongo:8.0";
    private static final Map<String, MongoDBContainer> RUNNING = new ConcurrentHashMap<>();

    public MongoTestResource() {}

    @Override
    public Map<String, String> start(Config config) {
        boolean configured = !config.getString("mongo.url", "").isBlank();
        if (!config.getBoolean("marlin.test.mongo.enabled", configured)) return Map.of();
        String image = config.getString("marlin.test.mongo.image", DEFAULT_IMAGE);
        String database = config.getString("marlin.test.mongo.database", "marlin_test");
        MongoDBContainer container = RUNNING.computeIfAbsent(image, MongoTestResource::startContainer);
        return Map.of("mongo.url", container.getReplicaSetUrl(), "mongo.database", database);
    }

    private static MongoDBContainer startContainer(String image) {
        MongoDBContainer container = new MongoDBContainer(DockerImageName.parse(image)).withReplicaSet();
        try {
            container.start();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Tests need Docker to run MongoDB (marlin-testcontainers), but it didn't start: "
                + e.getMessage() + ". Start Docker, or set marlin.test.mongo.enabled: false in application-test.yml.", e);
        }
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(container::stop));
        return container;
    }
}
