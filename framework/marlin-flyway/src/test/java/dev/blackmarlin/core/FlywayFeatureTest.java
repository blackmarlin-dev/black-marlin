package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** FlywayFeature is found through ServiceLoader, as in an app, and runs before the server listens. */
class FlywayFeatureTest {

    private final List<RunningApp> started = new ArrayList<>();

    @AfterEach
    void stop() {
        started.forEach(RunningApp::stop);
    }

    private static String memoryDb() {
        return "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
    }

    private RunningApp start(String... args) {
        List<String> all = new ArrayList<>(List.of("--marlin.server.port=0", "--marlin.server.host=127.0.0.1"));
        all.addAll(List.of(args));
        Config config = Config.load(Path.of("."), all.toArray(String[]::new), Map.of(), getClass().getClassLoader());
        RunningApp app = new MarlinApp(config).listen();
        started.add(app);
        return app;
    }

    @Test
    void migratesTheDatabaseBeforeListening() throws Exception {
        String url = memoryDb();
        start("--db.url=" + url, "--db.user=sa", "--db.password=");
        try (Connection c = DriverManager.getConnection(url, "sa", "")) {
            c.createStatement().executeUpdate("insert into payments (id, amount) values (random_uuid(), 9.99)");
            ResultSet status = c.createStatement().executeQuery("select status from payments");
            status.next();
            assertEquals("PENDING", status.getString(1));
            ResultSet history = c.createStatement().executeQuery(
                "select count(*) from \"flyway_schema_history\" where \"version\" is not null and \"success\"");
            history.next();
            assertEquals(2, history.getInt(1));
        }
    }

    @Test
    void aSecondStartFindsNothingToDo() {
        String url = memoryDb();
        start("--db.url=" + url, "--db.user=sa");
        start("--db.url=" + url, "--db.user=sa");
    }

    @Test
    void noDatabaseUrlMeansNoMigrations() {
        start();
    }

    @Test
    void migrationsCanBeTurnedOff() {
        start("--db.url=jdbc:h2:tcp://127.0.0.1:1/nothing", "--marlin.flyway.enabled=false");
    }

    @Test
    void turningMigrationsOnWithoutAUrlNamesTheMissingKey() {
        ConfigException e = assertThrows(ConfigException.class, () -> start("--marlin.flyway.enabled=true"));
        assertEquals("marlin.flyway.enabled is true, but db.url isn't set. Set db.url (or DB_URL), or point"
            + " marlin.flyway.datasource at the prefix your database config uses.", e.getMessage());
    }

    @Test
    void anUnreachableDatabaseStopsTheStartAndSaysWhatToCheck() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> start("--db.url=jdbc:h2:tcp://127.0.0.1:1/nothing", "--db.user=sa"));
        assertTrue(e.getMessage().startsWith("Can't connect to the database at jdbc:h2:tcp://127.0.0.1:1/nothing to run"
            + " migrations: "), e.getMessage());
        assertTrue(e.getMessage().endsWith("Start the database, check db.url, db.user and db.password (DB_URL, DB_USER,"
            + " DB_PASSWORD in .env), or turn migrations off with marlin.flyway.enabled: false."), e.getMessage());
    }

    @Test
    void aBrokenMigrationStopsTheStartAndNamesTheFile() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> start("--db.url=" + memoryDb(), "--db.user=sa", "--marlin.flyway.locations=classpath:db/broken"));
        assertTrue(e.getMessage().startsWith("Database migration failed: "), e.getMessage());
        assertTrue(e.getMessage().contains("V1__typo.sql"), e.getMessage());
        assertTrue(e.getMessage().endsWith("If it already ran somewhere, don't edit it: add a new migration that makes"
            + " the change."), e.getMessage());
    }
}
