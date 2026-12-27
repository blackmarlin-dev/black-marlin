package dev.blackmarlin.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.ConfigException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class LogSettingsTest {

    private static LogSettings resolve(Map<String, String> config, Map<String, String> env, Properties props,
                                       boolean terminal) {
        return LogSettings.resolve(key -> Optional.ofNullable(config.get(key)), config.keySet(), "com.example",
            env, props, terminal, true);
    }

    private static LogSettings resolve(Map<String, String> config) {
        return resolve(config, Map.of(), new Properties(), false);
    }

    @Test
    void defaultsToInfoWithColourOnlyOnATerminal() {
        assertEquals(Level.INFO, resolve(Map.of()).root());
        assertFalse(resolve(Map.of()).color());
        assertTrue(resolve(Map.of(), Map.of(), new Properties(), true).color());
        assertFalse(resolve(Map.of()).allFrames());
    }

    @Test
    void formatIsTextUnlessJsonIsChosen() {
        assertFalse(resolve(Map.of()).json());
        assertTrue(resolve(Map.of("marlin.log.format", "JSON")).json());
        assertTrue(resolve(Map.of(), Map.of("MARLIN_LOG_FORMAT", "json"), new Properties(), false).json());
        ConfigException e = assertThrows(ConfigException.class, () -> resolve(Map.of("marlin.log.format", "logfmt")));
        assertEquals("marlin.log.format must be text or json, but is 'logfmt'. Use text for readable console lines,"
            + " or json for one JSON object per line.", e.getMessage());
    }

    @Test
    void noisyLibrariesAreQuietUnlessConfigured() {
        assertEquals(Level.WARN, resolve(Map.of()).levelFor("org.flywaydb.core.FlywayExecutor"));
        assertEquals(Level.INFO, resolve(Map.of("marlin.log.levels.org.flywaydb", "info"))
            .levelFor("org.flywaydb.core.FlywayExecutor"));
        assertEquals(Level.DEBUG, resolve(Map.of("marlin.log.levels.org", "debug"))
            .levelFor("org.flywaydb.core.FlywayExecutor"));
        assertEquals(Level.WARN, resolve(Map.of()).levelFor("tc.postgres:17-alpine"));
        assertEquals(Level.ERROR, resolve(Map.of()).levelFor("org.testcontainers.dockerclient.DockerClientProviderStrategy"));
        assertEquals(Level.INFO, resolve(Map.of("marlin.log.levels.org.testcontainers", "info"))
            .levelFor("org.testcontainers.dockerclient.DockerClientProviderStrategy"));
        assertEquals(Level.WARN, resolve(Map.of()).levelFor("org.apache.kafka.clients.consumer.ConsumerConfig"));
        assertEquals(Level.INFO, resolve(Map.of("marlin.log.levels.org.apache.kafka", "info"))
            .levelFor("org.apache.kafka.clients.consumer.ConsumerConfig"));
    }

    @Test
    void theLongestMatchingPrefixDecides() {
        LogSettings s = resolve(Map.of(
            "marlin.log.level", "warn",
            "marlin.log.levels.com.zaxxer", "debug",
            "marlin.log.levels.com.zaxxer.hikari", "error"));
        assertEquals(Level.ERROR, s.levelFor("com.zaxxer.hikari.pool.HikariPool"));
        assertEquals(Level.DEBUG, s.levelFor("com.zaxxer.Other"));
        assertEquals(Level.DEBUG, s.levelFor("com.zaxxer"));
        assertEquals(Level.WARN, s.levelFor("com.zaxxerx.Thing"), "prefixes match whole name parts");
    }

    @Test
    void systemPropertiesBeatEnvironmentVariablesWhichBeatConfig() {
        Map<String, String> config = Map.of("marlin.log.level", "error");
        assertEquals(Level.ERROR, resolve(config).root());
        assertEquals(Level.DEBUG, resolve(config, Map.of("MARLIN_LOG_LEVEL", "debug"), new Properties(), false).root());
        Properties props = new Properties();
        props.setProperty("marlin.log.level", "trace");
        assertEquals(Level.TRACE, resolve(config, Map.of("MARLIN_LOG_LEVEL", "debug"), props, false).root());
    }

    @Test
    void loggerLevelsCanComeFromSystemProperties() {
        Properties props = new Properties();
        props.setProperty("marlin.log.levels.org.flywaydb", "warn");
        assertEquals(Level.WARN, resolve(Map.of(), Map.of(), props, false).levelFor("org.flywaydb.core.Flyway"));
    }

    @Test
    void aBadLevelNamesTheAcceptedValues() {
        ConfigException e = assertThrows(ConfigException.class, () -> resolve(Map.of("marlin.log.level", "loud")));
        assertEquals("marlin.log.level must be trace, debug, info, warn, error or off, but is 'loud'."
            + " Change it to one of those.", e.getMessage());
        e = assertThrows(ConfigException.class, () -> resolve(Map.of("marlin.log.levels.com.acme", "verbose")));
        assertTrue(e.getMessage().startsWith("marlin.log.levels.com.acme must be trace"), e.getMessage());
        assertEquals(Level.WARN, resolve(Map.of("marlin.log.level", "WARNING")).root());
    }

    @Test
    void colourFollowsNoColorAndForceColor() {
        assertFalse(resolve(Map.of(), Map.of("NO_COLOR", "1"), new Properties(), true).color());
        assertTrue(resolve(Map.of(), Map.of("FORCE_COLOR", "1"), new Properties(), false).color());
        assertTrue(resolve(Map.of(), Map.of("CLICOLOR_FORCE", "1"), new Properties(), false).color());
        assertFalse(resolve(Map.of(), Map.of("FORCE_COLOR", "0"), new Properties(), false).color());
        assertFalse(resolve(Map.of(), Map.of("TERM", "dumb"), new Properties(), true).color());
    }

    @Test
    void colourCanBeSetOutright() {
        assertTrue(resolve(Map.of("marlin.log.color", "always"), Map.of("NO_COLOR", "1"), new Properties(), false).color());
        assertFalse(resolve(Map.of("marlin.log.color", "never"), Map.of(), new Properties(), true).color());
        ConfigException e = assertThrows(ConfigException.class, () -> resolve(Map.of("marlin.log.color", "yes")));
        assertEquals("marlin.log.color must be auto, always or never, but is 'yes'. Change it to one of those.",
            e.getMessage());
    }

    @Test
    void framesAreYoursOrAll() {
        assertTrue(resolve(Map.of("marlin.log.frames", "all")).allFrames());
        ConfigException e = assertThrows(ConfigException.class, () -> resolve(Map.of("marlin.log.frames", "some")));
        assertEquals("marlin.log.frames must be yours or all, but is 'some'."
            + " Use yours to fold library frames, or all to print every frame.", e.getMessage());
    }

    @Test
    void offShowsNothing() {
        assertFalse(Level.OFF.shows(Level.ERROR));
        assertTrue(Level.WARN.shows(Level.ERROR));
        assertFalse(Level.WARN.shows(Level.INFO));
        assertEquals(List.of(Level.TRACE, Level.DEBUG, Level.INFO, Level.WARN, Level.ERROR, Level.OFF),
            List.of(Level.values()));
    }
}
