package dev.blackmarlin.testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MongoTestResourceTest {
    private static Config config(String... args) {
        return Config.load(Path.of("build/no-config"), args, Map.of(), MongoTestResourceTest.class.getClassLoader());
    }

    @Test
    void doesNotStartMongoForTestSuitesWithoutMongoConfiguration() {
        assertEquals(Map.of(), new MongoTestResource().start(config()));
    }

    @Test
    void canBeDisabledEvenWhenMongoIsConfigured() {
        assertEquals(Map.of(), new MongoTestResource().start(config(
            "--mongo.url=mongodb://localhost:27017", "--marlin.test.mongo.enabled=false")));
    }
}
