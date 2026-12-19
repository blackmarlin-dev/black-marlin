package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigReloader;
import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.testing.MarlinTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/** A rotated database password: checked before the reload, then new connections use it and old ones retire. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class CredentialRotationTest {

    private static void write(Path dir, String url, String password) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), "db:\n  url: \"" + url + "\"\n  user: rotator\n  password: "
            + password + "\n  pool-size: 2\n");
    }

    private static long sessions(Db admin) {
        return admin.queryOne("select count(*) from pg_stat_activity where usename = 'rotator'", r -> r.getLong(1)).orElseThrow();
    }

    /** Postgres ends a closed connection's backend shortly after the close, so wait for it to leave. */
    private static long sessionsAfterClose(Db admin) throws InterruptedException {
        long until = System.nanoTime() + 5_000_000_000L;
        long count = sessions(admin);
        while (count > 0 && System.nanoTime() < until) {
            Thread.sleep(25);
            count = sessions(admin);
        }
        return count;
    }

    @Test
    void aNewPasswordIsCheckedThenUsedWhileOldConnectionsRetire(Db admin, Config testConfig, @TempDir Path dir) throws Exception {
        String url = testConfig.require("db.url");
        admin.update("drop role if exists rotator");
        admin.update("create role rotator login password 'one'");
        write(dir, url, "one");
        Config config = Config.load(dir, new String[] {"--marlin.config.reload.watch=false"}, Map.of(),
            CredentialRotationTest.class.getClassLoader());
        Container container = new Container();
        ConfigReloader reloader = new ConfigReloader(config, container);
        Db db = Db.builder().fromConfig(config, "db").build();
        try {
            assertEquals(1, db.queryOne("select 1", r -> r.getInt(1)).orElseThrow());
            assertEquals(1, sessions(admin), "one idle connection, opened with the old password");

            admin.update("alter role rotator password 'two'");
            write(dir, url, "three");
            ConfigReloader.Change refused = reloader.reload();
            assertFalse(refused.applied());
            assertTrue(refused.error().startsWith("The new db.password didn't work: the database at " + url + " refused them ("),
                refused.error());
            assertTrue(refused.error().endsWith("Create the new user or password in the database first, then change db.user and"
                + " db.password"), refused.error());
            assertEquals(1, db.queryOne("select 1", r -> r.getInt(1)).orElseThrow(), "still works on the old connection");

            write(dir, url, "two");
            ConfigReloader.Change rotated = reloader.reload();
            assertTrue(rotated.applied(), rotated.error());
            assertEquals(List.of("db.password"), rotated.live());
            assertEquals(List.of(), rotated.restartRequired());
            assertEquals("secret", rotated.hashes().get("db.password"));
            assertEquals(0, sessionsAfterClose(admin), "the idle connection opened with the old password closed");

            // A connection in use when the password changes finishes its work, then closes.
            db.inTransaction(() -> {
                assertEquals(1, sessions(admin));
                admin.update("alter role rotator password 'four'");
                write(dir, url, "four");
                assertTrue(reloader.reload().applied());
                assertEquals(1, db.queryOne("select 1", r -> r.getInt(1)).orElseThrow(), "the transaction carries on");
                return null;
            });
            assertEquals(0, sessionsAfterClose(admin), "returned after the rotation, so closed rather than pooled");
            assertEquals(1, db.queryOne("select 1", r -> r.getInt(1)).orElseThrow());
            assertEquals(1, sessions(admin));
        } finally {
            db.close();
            admin.update("drop role if exists rotator");
        }
    }
}
