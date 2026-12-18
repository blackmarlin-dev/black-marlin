package dev.blackmarlin.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.core.spi.Broadcast;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Reload triggers: a watched folder and a broadcast. The reload itself is tested with generated readers in the processor. */
class ConfigReloaderTest {

    record Rate(Live<Integer> perMinute) {
    }

    /** What the processor would generate for Rate. */
    static final ConfigReader<Rate> READER = new ConfigReader<>() {
        private final List<ConfigKey> keys = List.of(
            new ConfigKey("rate.per-minute", "int", ConfigKey.Shape.VALUE, "60", false, "", true));

        @Override
        public Class<Rate> type() {
            return Rate.class;
        }

        @Override
        public String prefix() {
            return "rate";
        }

        @Override
        public List<ConfigKey> keys() {
            return keys;
        }

        @Override
        public Rate read(Config config) {
            ConfigRead in = new ConfigRead(config, "Rate", "rate", keys);
            var perMinute = in.value("rate.per-minute", "60", ConfigType.INT);
            in.finish(new dev.blackmarlin.core.validation.Violations());
            return new Rate(Live.of(perMinute));
        }

        @Override
        public void update(Rate current, Rate fresh, LiveChanges changes) {
            changes.set(current.perMinute(), fresh.perMinute().get());
        }
    };

    private static void write(Path dir, String yaml) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), yaml);
    }

    private static ConfigReloader reloader(Path dir, Container container) {
        Config startup = Config.load(dir, new String[0], Map.of(), ConfigReloaderTest.class.getClassLoader());
        container.register(Config.class, startup);
        ConfigReloader reloader = new ConfigReloader(startup, container);
        container.register(ConfigReloader.class, reloader);
        return reloader;
    }

    @Test
    void aChangeInTheConfigFolderReloads(@TempDir Path dir) throws Exception {
        write(dir, "rate:\n  per-minute: 60\n");
        Container container = new Container();
        ConfigReloader reloader = reloader(dir, container);
        Rate rate = ConfigRecords.bind(container, Rate.class, READER);
        reloader.onStart();
        try {
            write(dir, "rate:\n  per-minute: 90\n");
            // macOS's watcher polls every few seconds; Linux reports at once.
            Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
            while (rate.perMinute().get() != 90 && Instant.now().isBefore(deadline)) {
                Thread.sleep(100);
            }
            assertEquals(90, rate.perMinute().get());
            assertEquals(2, reloader.version());
            assertTrue(reloader.history().getFirst().trigger().contains("application.yml"), reloader.history().toString());
        } finally {
            reloader.onStop();
        }
    }

    @Test
    void reloadEverywhereGoesThroughTheBroadcast(@TempDir Path dir) throws Exception {
        write(dir, "rate:\n  per-minute: 60\n");
        Container container = new Container();
        ConfigReloader reloader = reloader(dir, container);
        Rate rate = ConfigRecords.bind(container, Rate.class, READER);
        reloader.connect(Broadcast.local());
        write(dir, "rate:\n  per-minute: 75\nmarlin:\n  server:\n    port: 9001\n");
        reloader.reloadEverywhere();
        assertEquals(75, rate.perMinute().get());
        ConfigReloader.Change change = reloader.history().getFirst();
        assertEquals("a reload asked for on another instance", change.trigger());
        assertEquals(List.of("marlin.server.port"), change.restartRequired(), "keys no record reads need a restart too");
    }

    @Test
    void nothingChangedIsNotANewVersion(@TempDir Path dir) throws Exception {
        write(dir, "rate:\n  per-minute: 60\n");
        Container container = new Container();
        ConfigReloader reloader = reloader(dir, container);
        ConfigRecords.bind(container, Rate.class, READER);
        ConfigReloader.Change change = reloader.reload();
        assertTrue(change.applied());
        assertEquals(1, change.version());
        assertTrue(reloader.history().isEmpty());
    }

    @Test
    void watchersCheckNewCredentialsBeforeAnythingChanges(@TempDir Path dir) throws Exception {
        write(dir, "db:\n  password: one\n  url: jdbc:x\nrate:\n  per-minute: 60\n");
        Container container = new Container();
        ConfigReloader reloader = reloader(dir, container);
        Rate rate = ConfigRecords.bind(container, Rate.class, READER);
        Config startup = container.get(Config.class);
        List<String> applied = new java.util.ArrayList<>();
        startup.watch(List.of("db.password"), new ConfigChange() {
            @Override
            public void check(Config fresh) {
                if (fresh.require("db.password").equals("wrong")) {
                    throw new IllegalStateException("the database refused the password");
                }
            }

            @Override
            public void apply(Config fresh) {
                applied.add(fresh.require("db.password"));
            }
        });
        assertTrue(startup.watched("db.password"));

        write(dir, "db:\n  password: two\n  url: jdbc:x\nrate:\n  per-minute: 61\n");
        ConfigReloader.Change ok = reloader.reload();
        assertTrue(ok.applied());
        assertEquals(List.of("two"), applied);
        assertEquals(List.of("db.password", "rate.per-minute"), ok.live());
        assertEquals(List.of(), ok.restartRequired(), "a watched key needs no restart");
        assertEquals("secret", ok.hashes().get("db.password"));

        write(dir, "db:\n  password: wrong\n  url: jdbc:x\nrate:\n  per-minute: 99\n");
        ConfigReloader.Change rejected = reloader.reload();
        assertFalse(rejected.applied());
        assertEquals("The new db.password didn't work: the database refused the password", rejected.error());
        assertEquals(61, rate.perMinute().get(), "nothing changed, Live values included");
        assertEquals(List.of("two"), applied);

        write(dir, "db:\n  password: two\n  url: jdbc:y\nrate:\n  per-minute: 61\n");
        assertEquals(List.of("db.url"), reloader.reload().restartRequired(), "an unwatched key still waits for a restart");
    }
}
