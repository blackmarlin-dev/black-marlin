package dev.blackmarlin.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
        var values = MiniYaml.parse("""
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
}
