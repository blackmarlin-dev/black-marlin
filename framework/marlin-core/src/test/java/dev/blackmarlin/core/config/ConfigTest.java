package dev.blackmarlin.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ConfigTest {

    private static final Path HERE = Path.of(".");
    private static final ClassLoader LOADER = ConfigTest.class.getClassLoader();

    @Test
    void environmentOverridesYamlDefaults() {
        Config config = Config.load(HERE, new String[0], Map.of("MARLIN_SERVER_PORT", "9090"), LOADER);
        assertEquals(9090, config.getInt("marlin.server.port", 0));
        assertEquals("environment MARLIN_SERVER_PORT", config.source("marlin.server.port").orElseThrow());
    }

    @Test
    void durationsTakeShortFormsAndIso() {
        Config config = Config.load(HERE, new String[] {"--t.a=500ms", "--t.b=10s", "--t.c=2m", "--t.d=PT1H", "--t.e=soon", "--t.f=90d"}, Map.of(), LOADER);
        assertEquals(java.time.Duration.ofMillis(500), config.getDuration("t.a", null));
        assertEquals(java.time.Duration.ofSeconds(10), config.getDuration("t.b", null));
        assertEquals(java.time.Duration.ofMinutes(2), config.getDuration("t.c", null));
        assertEquals(java.time.Duration.ofHours(1), config.getDuration("t.d", null));
        assertEquals(java.time.Duration.ofDays(90), config.getDuration("t.f", null));
        ConfigException e = assertThrows(ConfigException.class, () -> config.getDuration("t.e", null));
        assertTrue(e.getMessage().contains("500ms, 10s, 2m or PT10S"), e.getMessage());
    }

    @Test
    void lookupFallsBackToTheEnvironmentForKeysNoFileSets() {
        Config config = Config.load(HERE, new String[] {"--payments.timeout=5s"}, Map.of("PAYMENTS_GATEWAY_URL", "https://pay"), LOADER);
        assertTrue(config.get("payments.gateway-url").isEmpty(), "get keeps reading only files and flags");
        assertEquals("https://pay", config.lookup("payments.gateway-url").orElseThrow());
        assertEquals("environment PAYMENTS_GATEWAY_URL", config.lookupSource("payments.gateway-url").orElseThrow());
        assertEquals("5s", config.lookup("payments.timeout").orElseThrow());
        assertEquals("command line", config.lookupSource("payments.timeout").orElseThrow());
        assertTrue(config.lookup("payments.region").isEmpty());
        assertTrue(config.keys().contains("payments.timeout"));
    }

    @Test
    void commandLineWins() {
        Config config = Config.load(HERE, new String[] {"--marlin.server.port=7000"}, Map.of("MARLIN_SERVER_PORT", "9090"), LOADER);
        assertEquals(7000, config.getInt("marlin.server.port", 0));
    }

    @Test
    void missingProfileFileFailsStartup() {
        assertThrows(ConfigException.class, () -> Config.load(HERE, new String[] {"--profile=prd"}, Map.of(), LOADER));
    }

    @Test
    void readsNestedYaml() {
        var values = Yaml.parse("""
            marlin:
              server:
                port: 8081   # comment
            app:
              name: "Black Marlin"
              tags:
                - one
                - two
            """, "test");
        assertEquals("8081", values.get("marlin.server.port"));
        assertEquals("Black Marlin", values.get("app.name"));
        assertEquals("two", values.get("app.tags[1]"));
    }

    @Test
    void keepsValuesExactlyAsWritten() {
        var values = Yaml.parse("""
            app:
              version: 1.10
              build: 0012
              big: 1e3
              enabled: yes
              key: ${API_KEY:dev-only-key}
              empty: ''
            """, "test");
        assertEquals("1.10", values.get("app.version"));
        assertEquals("0012", values.get("app.build"));
        assertEquals("1e3", values.get("app.big"));
        assertEquals("yes", values.get("app.enabled"));
        assertEquals("${API_KEY:dev-only-key}", values.get("app.key"));
        assertEquals("", values.get("app.empty"));
    }

    @Test
    void emptyAndNullValuesLeaveTheKeyUnset() {
        var values = Yaml.parse("""
            app:
              a:
              b: ~
              c: null
              d: "null"
            """, "test");
        assertFalse(values.containsKey("app.a"));
        assertFalse(values.containsKey("app.b"));
        assertFalse(values.containsKey("app.c"));
        assertEquals("null", values.get("app.d"));
    }

    @Test
    void flattensListsOfMaps() {
        var values = Yaml.parse("""
            routes:
              - path: /a
                roles: [admin, ops]
              - path: /b
            """, "test");
        assertEquals("/a", values.get("routes[0].path"));
        assertEquals("ops", values.get("routes[0].roles[1]"));
        assertEquals("/b", values.get("routes[1].path"));
    }

    @Test
    void laterDocumentsOverrideEarlierOnes() {
        var values = Yaml.parse("""
            port: 8080
            ---
            port: 9090
            """, "test");
        assertEquals("9090", values.get("port"));
    }

    @Test
    void duplicateKeysFailWithTheLine() {
        var error = assertThrows(ConfigException.class, () -> Yaml.parse("""
            marlin:
              port: 1
              port: 2
            """, "application.yml"));
        assertEquals("application.yml line 3: 'marlin.port' is set twice. Keep one of them.", error.getMessage());
    }

    @Test
    void invalidYamlNamesTheFileAndHowToFix() {
        var error = assertThrows(ConfigException.class, () -> Yaml.parse("app: [unclosed\n", "application.yml"));
        assertTrue(error.getMessage().startsWith("application.yml isn't valid YAML"), error.getMessage());
        assertTrue(error.getMessage().contains("Fix the syntax"), error.getMessage());
    }

    @Test
    void tabsInIndentationAreRejected() {
        var error = assertThrows(ConfigException.class, () -> Yaml.parse("app:\n\tname: x\n", "application.yml"));
        assertEquals("application.yml line 2: use spaces, not tabs, for indentation", error.getMessage());
    }

    @Test
    void sizesAreWrittenWithBinaryUnits() {
        Config config = Config.load(HERE, new String[] {"--s.a=512KB", "--s.b=10mb", "--s.c=2 GB", "--s.d=100", "--s.e=lots"}, Map.of(), LOADER);
        assertEquals(512L * 1024, config.getSize("s.a", 0));
        assertEquals(10L << 20, config.getSize("s.b", 0));
        assertEquals(2L << 30, config.getSize("s.c", 0));
        assertEquals(100, config.getSize("s.d", 0));
        assertEquals(7, config.getSize("s.missing", 7));
        ConfigException e = org.junit.jupiter.api.Assertions.assertThrows(ConfigException.class, () -> config.getSize("s.e", 0));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("a size such as 512KB, 10MB or 2GB"), e.getMessage());
        assertEquals("10MB", Config.formatSize(10L << 20));
        assertEquals("1.5KB", Config.formatSize(1536));
        assertEquals("999B", Config.formatSize(999));
    }
}
