package dev.blackmarlin.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Choosing the sources: marlin.config.env-files, marlin.config.import, lists across files, and typed reads. */
class ConfigSourcesTest {

    private static final ClassLoader LOADER = ConfigSourcesTest.class.getClassLoader();

    @TempDir
    Path dir;

    private void write(String name, String text) throws IOException {
        Path file = dir.resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private Config load(Map<String, String> env, String... args) {
        return Config.load(dir, args, env, LOADER);
    }

    @Test
    void envFilesAreReadInTheListedOrderWithProfiles() throws IOException {
        write(".env", "GREETING=from .env\nNAME=ada\n");
        write(".env.local", "GREETING=from .env.local\n");
        write(".env.dev", "NAME=grace\n");
        write("config/application.yml", "greeting: ${GREETING}\nname: ${NAME}\n");
        write("config/application-dev.yml", "marlin:\n  config:\n    env-files: [.env, .env.local, \".env.{profile}\"]\n");
        Config config = load(Map.of(), "--profile=dev");
        assertEquals("from .env.local", config.require("greeting"));
        assertEquals("grace", config.require("name"));
    }

    @Test
    void anEmptyListReadsNoEnvFile() throws IOException {
        write(".env", "GREETING=from .env\n");
        write("config/application.yml", "greeting: ${GREETING:none}\nmarlin:\n  config:\n    env-files: [.env]\n");
        write("config/application-prod.yml", "marlin:\n  config:\n    env-files: []\n");
        assertEquals("from .env", load(Map.of()).require("greeting"));
        assertEquals("none", load(Map.of(), "--profile=prod").require("greeting"));
        assertEquals("none", load(Map.of("MARLIN_CONFIG_ENV_FILES", "")).require("greeting"));
    }

    @Test
    void aListInALaterFileReplacesTheEarlierOne() throws IOException {
        write("config/application.yml", "shop:\n  currencies: [EUR, USD, GBP]\n  regions: [eu]\n");
        write("config/application-prod.yml", "shop:\n  currencies:\n    - NGN\n  regions: []\n");
        Config config = load(Map.of(), "--profile=prod");
        assertEquals(List.of("NGN"), config.getList("shop.currencies"));
        assertEquals(List.of(), config.getList("shop.regions"));
        assertEquals(Optional.empty(), config.get("shop.currencies[1]"));
    }

    @Test
    void importedFilesOverrideTheProfileFilesInOrder() throws IOException {
        write("config/application.yml", """
            payments:
              url: https://base
              timeout: 5s
            marlin:
              config:
                import:
                  - config/payments.yml
                  - "optional:config/payments-{profile}.yml"
                  - optional:/no/such/file.yml
            """);
        write("config/application-prod.yml", "payments:\n  timeout: 9s\n");
        write("config/payments.yml", "payments:\n  url: https://imported\n  timeout: 7s\n");
        write("config/payments-prod.yml", "payments:\n  url: https://prod\n");
        Config config = load(Map.of(), "--profile=prod");
        assertEquals("https://prod", config.require("payments.url"));
        assertEquals("7s", config.require("payments.timeout"));
        assertEquals(Optional.of("config/payments-prod.yml"), config.source("payments.url"));
        assertEquals("https://env", load(Map.of("PAYMENTS_URL", "https://env"), "--profile=prod").require("payments.url"));
    }

    @Test
    void importsComeFromTheEnvironmentAndFlagsToo() throws IOException {
        write("extra.yml", "feature:\n  on: true\n");
        assertEquals("true", load(Map.of("MARLIN_CONFIG_IMPORT", "extra.yml")).require("feature.on"));
        assertEquals("true", load(Map.of(), "--marlin.config.import=extra.yml").require("feature.on"));
    }

    @Test
    void aMissingImportNamesTheFix() throws IOException {
        write("config/application.yml", "marlin:\n  config:\n    import: [config/payments.yml]\n");
        ConfigException e = assertThrows(ConfigException.class, () -> load(Map.of()));
        assertEquals("marlin.config.import lists config/payments.yml, which doesn't exist (looked for "
            + dir.resolve("config/payments.yml").toAbsolutePath().normalize() + "). Fix the path, or write"
            + " optional:config/payments.yml to skip it when it's missing.", e.getMessage());
    }

    @Test
    void anImportedFileCantImportMore() throws IOException {
        write("config/application.yml", "marlin:\n  config:\n    import: [a.yml]\n");
        write("a.yml", "marlin:\n  config:\n    import: [b.yml]\n");
        ConfigException e = assertThrows(ConfigException.class, () -> load(Map.of()));
        assertEquals("a.yml sets marlin.config.import, but an imported file can't import more files. Move the import to"
            + " application.yml or a profile file.", e.getMessage());
    }

    @Test
    void oneKeyIsReadWithTheRecordsConversions() throws IOException {
        write("config/application.yml", "payments:\n  timeout: 10s\n  retries: three\n  mode: test-only\n");
        Config config = load(Map.of("PAYMENTS_LIMIT", "250"));
        assertEquals(Optional.of(Duration.ofSeconds(10)), config.get("payments.timeout", Duration.class));
        assertEquals(250, config.require("payments.limit", int.class));
        assertEquals(Mode.TEST_ONLY, config.require("payments.mode", Mode.class));
        assertEquals(Optional.empty(), config.get("payments.region", String.class));
        ConfigException wrong = assertThrows(ConfigException.class, () -> config.get("payments.retries", Integer.class));
        assertEquals("payments.retries must be a whole number, but is 'three' (from config/application.yml).", wrong.getMessage());
        ConfigException missing = assertThrows(ConfigException.class, () -> config.require("payments.region", String.class));
        assertEquals("Missing required config key 'payments.region'. Set it in application.yml or as the environment variable"
            + " PAYMENTS_REGION.", missing.getMessage());
        IllegalArgumentException type = assertThrows(IllegalArgumentException.class, () -> config.get("payments.timeout", List.class));
        assertEquals("Config can't convert to List. Use String, int, long, double, boolean, BigDecimal, Duration, URI, Path,"
            + " LocalTime, ZoneId, Secret or an enum, or read a @Config record.", type.getMessage());
    }

    @Test
    void aMissingKeyReadFromAVariableNamesThatVariable() throws IOException {
        write("config/application.yml", "ai:\n  anthropic:\n    model: ${ANTHROPIC_MODEL:}\n");
        Config config = load(Map.of());
        ConfigException missing = assertThrows(ConfigException.class, () -> config.require("ai.anthropic.model"));
        assertEquals("Missing required config key 'ai.anthropic.model'. Set ANTHROPIC_MODEL in the environment or .env:"
            + " config/application.yml reads the key from ${ANTHROPIC_MODEL}.", missing.getMessage());
        assertEquals("claude-test", load(Map.of("ANTHROPIC_MODEL", "claude-test")).require("ai.anthropic.model"));
    }

    enum Mode { LIVE, TEST_ONLY }
}
