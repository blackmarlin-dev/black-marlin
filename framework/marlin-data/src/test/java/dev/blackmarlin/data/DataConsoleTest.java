package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The SQL console's switches and who it answers (ADR 0042). */
class DataConsoleTest {

    @TempDir
    Path dir;

    private Config load(String... args) {
        // A profile needs its file; empty ones are enough here.
        try {
            java.nio.file.Files.createDirectories(dir.resolve("config"));
            for (String profile : new String[] {"dev", "staging", "prod"}) {
                java.nio.file.Files.writeString(dir.resolve("config/application-" + profile + ".yml"), "app:\n  name: shop\n");
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return Config.load(dir, args, Map.of(), DataConsoleTest.class.getClassLoader());
    }

    @Test
    void onWithTheDevUiInTheDevProfile() {
        assertTrue(DataConsole.enabled(load("--profile=dev"), true));
        assertFalse(DataConsole.enabled(load("--profile=dev"), false), "off with the Dev UI");
        assertFalse(DataConsole.enabled(load("--profile=dev", "--marlin.dev.console.enabled=false"), true));
    }

    @Test
    void offElsewhereEvenWithTheDevUiOn() {
        assertFalse(DataConsole.enabled(load("--profile=staging"), true));
    }

    @Test
    void switchedOnOutsideDevTheAppDoesntStart() {
        ConfigException e = assertThrows(ConfigException.class,
            () -> DataConsole.enabled(load("--profile=prod", "--marlin.dev.console.enabled=true"), false));
        assertEquals("marlin.dev.console.enabled is on in the prod profile. The SQL console only runs in dev; remove the key"
            + " or set it to false.", e.getMessage());
    }

    @Test
    void onlyLoopbackAddressesCount() {
        assertTrue(DataConsole.loopback("127.0.0.1"));
        assertTrue(DataConsole.loopback("::1"));
        assertTrue(DataConsole.loopback("[::1]"));
        assertFalse(DataConsole.loopback("192.168.1.20"));
        assertFalse(DataConsole.loopback("10.0.0.1"));
        assertFalse(DataConsole.loopback("localhost"), "names aren't looked up");
        assertFalse(DataConsole.loopback(""));
    }

    @Test
    void settingsHaveDefaultsAndLimits() {
        DataConsole.Settings s = DataConsole.Settings.of(load("--profile=dev", "--marlin.dev.console.max-rows=0"));
        assertFalse(s.writes());
        assertEquals(5_000, s.timeout().toMillis());
        assertEquals(1, s.maxRows());
    }
}
