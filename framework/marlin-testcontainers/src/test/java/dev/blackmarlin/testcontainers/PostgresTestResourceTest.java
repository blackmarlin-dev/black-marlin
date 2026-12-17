package dev.blackmarlin.testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;

class PostgresTestResourceTest {

    private static Config config(String... args) {
        return Config.load(Path.of("."), args, Map.of(), PostgresTestResourceTest.class.getClassLoader());
    }

    @Test
    void turnedOffItAddsNothing() {
        assertEquals(Map.of(), new PostgresTestResource().start(config("--marlin.test.postgres.enabled=false")));
    }

    @Test
    void startsPostgresAndPointsTheDatasourceAtIt() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker isn't available here");

        Map<String, String> values = new PostgresTestResource().start(config("--marlin.test.postgres.datasource=orders"));
        assertTrue(values.get("orders.url").startsWith("jdbc:postgresql://"), values.toString());
        try (Connection c = DriverManager.getConnection(values.get("orders.url"), values.get("orders.user"),
                values.get("orders.password"))) {
            ResultSet r = c.createStatement().executeQuery("select 1");
            r.next();
            assertEquals(1, r.getInt(1));
        }
        assertEquals(values, new PostgresTestResource().start(config("--marlin.test.postgres.datasource=orders")),
            "one container per test run");
    }

    @Test
    void readsTheCurrentDockerContext(@TempDir Path docker) throws Exception {
        Files.writeString(docker.resolve("config.json"), "{\"auths\":{},\"currentContext\":\"colima\"}");
        String id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("colima".getBytes()));
        Path meta = Files.createDirectories(docker.resolve("contexts/meta").resolve(id));
        Files.writeString(meta.resolve("meta.json"),
            "{\"Name\":\"colima\",\"Endpoints\":{\"docker\":{\"Host\":\"unix:///Users/me/.colima/docker.sock\"}}}");

        assertEquals(Optional.of("unix:///Users/me/.colima/docker.sock"), DockerContext.endpoint(docker, Map.of()));
        assertEquals(Optional.empty(), DockerContext.endpoint(docker, Map.of("DOCKER_CONTEXT", "default")));
        assertEquals(Optional.empty(), DockerContext.endpoint(docker, Map.of("DOCKER_CONTEXT", "missing")));
        Files.writeString(docker.resolve("config.json"), "{}");
        assertEquals(Optional.empty(), DockerContext.endpoint(docker, Map.of()));
    }
}
