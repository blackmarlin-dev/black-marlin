package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.ConfigReloader;
import dev.blackmarlin.core.inject.Container;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * marlin.encryption: keys read from config, their mistakes, rotation through a reload, the old
 * marlin.data.encryption name, and values written before the keys moved to Encryptor.
 */
class EncryptionConfigTest {

    private static final String K1 = Base64.getEncoder().encodeToString(Encryption.generate());
    private static final String K2 = Base64.getEncoder().encodeToString(Encryption.generate());

    private static Config load(Path dir, String... args) {
        return Config.load(dir, args, Map.of(), EncryptionConfigTest.class.getClassLoader());
    }

    @Test
    void keysComeFromConfigAndSealPerColumn(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application-test.yml"), "marlin.flyway.enabled: false\n");
        Encryption keys = Encryption.fromConfig(load(dir, "--marlin.encryption.keys.k1=" + K1)).orElseThrow();
        assertEquals("k1", keys.primary(), "one key is the primary");
        byte[] sealed = keys.encrypt("GB-1", "customers.tax_id");
        assertArrayEquals("GB-1".getBytes(StandardCharsets.UTF_8), keys.decrypt(sealed, "customers.tax_id"));
        DataException elsewhere = assertThrows(DataException.class, () -> keys.decrypt(sealed, "customers.name"));
        assertTrue(elsewhere.getMessage().contains("copied from another column"), elsewhere.getMessage());
        assertTrue(Encryption.fromConfig(load(dir)).isEmpty(), "no keys outside the test profile");
        assertTrue(Encryption.fromConfig(load(dir, "--profile=test")).isPresent(), "random keys in tests");
    }

    @Test
    void mistakesNameTheFix(@TempDir Path dir) {
        ConfigException shortKey = assertThrows(ConfigException.class, () -> Encryption.fromConfig(load(dir,
            "--marlin.encryption.keys.k1=" + Base64.getEncoder().encodeToString(new byte[16]))));
        assertTrue(shortKey.getMessage().contains("is 16 bytes; keys are 32 random bytes (AES-256). Make one with `marlin"
            + " secrets set marlin.encryption.keys.k1 --generate`"), shortKey.getMessage());
        ConfigException noPrimary = assertThrows(ConfigException.class, () -> Encryption.fromConfig(load(dir,
            "--marlin.encryption.keys.k1=" + K1, "--marlin.encryption.keys.k2=" + K2)));
        assertTrue(noPrimary.getMessage().contains("has 2 keys") && noPrimary.getMessage().contains("but no primary"),
            noPrimary.getMessage());
        ConfigException unknown = assertThrows(ConfigException.class, () -> Encryption.fromConfig(load(dir,
            "--marlin.encryption.keys.k1=" + K1, "--marlin.encryption.primary=k9")));
        assertTrue(unknown.getMessage().contains("primary is k9, which isn't under marlin.encryption.keys (k1)"),
            unknown.getMessage());
        ConfigException index = assertThrows(ConfigException.class, () -> Encryption.fromConfig(load(dir,
            "--marlin.encryption.keys.k1=" + K1)).orElseThrow().index("GB-1", "customers.tax_id"));
        assertTrue(index.getMessage().contains("marlin.encryption.index-key isn't set"), index.getMessage());
    }

    @Test
    void aReloadThatAddsAPrimaryKeyRotatesWithoutARestart(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Path file = dir.resolve("config/application.yml");
        Files.writeString(file, "db.url: jdbc:h2:mem:" + UUID.randomUUID() + "\nmarlin.encryption.keys.k1: " + K1 + "\n");
        Config config = load(dir);
        try (Db db = Db.builder().fromConfig(config, "db").build()) {
            assertEquals("k1", db.encryption().orElseThrow().primary());
            ConfigReloader reloader = new ConfigReloader(config, new Container());

            Files.writeString(file, Files.readString(file) + "marlin.encryption.keys.k2: " + K2
                + "\nmarlin.encryption.primary: k2\n");
            ConfigReloader.Change rotated = reloader.reload();
            assertTrue(rotated.applied(), String.valueOf(rotated));
            assertTrue(rotated.restartRequired().isEmpty(), "new keys apply live: " + rotated);
            assertEquals("k2", db.encryption().orElseThrow().primary());

            Files.writeString(file, "db.url: jdbc:h2:mem:x\n");
            ConfigReloader.Change refused = reloader.reload();
            assertTrue(!refused.applied() && refused.error().contains("marlin.encryption has no keys any more"),
                String.valueOf(refused));
            assertEquals("k2", db.encryption().orElseThrow().primary(), "nothing changed");
        }
    }

    @Test
    void theOldNameStillWorksAndItsMessagesUseIt(@TempDir Path dir) {
        Encryption keys = Encryption.fromConfig(load(dir, "--marlin.data.encryption.keys.k1=" + K1)).orElseThrow();
        assertEquals("k1", keys.primary());
        assertEquals("GB-1", new String(keys.decrypt(keys.encrypt("GB-1", "customers.tax_id"), "customers.tax_id"),
            StandardCharsets.UTF_8));
        ConfigException index = assertThrows(ConfigException.class, () -> keys.index("GB-1", "customers.tax_id"));
        assertTrue(index.getMessage().contains("marlin.data.encryption.index-key isn't set"), index.getMessage());
        ConfigException both = assertThrows(ConfigException.class, () -> Encryption.fromConfig(load(dir,
            "--marlin.data.encryption.keys.k1=" + K1, "--marlin.encryption.keys.k2=" + K2)));
        assertTrue(both.getMessage().contains("Both marlin.encryption.keys and marlin.data.encryption.keys are set. Keep one"),
            both.getMessage());
    }

    @Test
    void valuesWrittenBeforeTheMoveStillDecrypt() {
        // Written by marlin-data's own Encryption before ADR 0053, with k1 = bytes 0..31 and the
        // index key = bytes 100..131.
        byte[] k1 = new byte[32];
        byte[] indexKey = new byte[32];
        for (int i = 0; i < 32; i++) {
            k1[i] = (byte) i;
            indexKey[i] = (byte) (100 + i);
        }
        Encryption keys = Encryption.of(Map.of("k1", k1), "k1", indexKey);
        byte[] sealed = Base64.getDecoder().decode("AQJrMZ2tgzdSeKyR1TkPfOztLd+4MzL1SZW8nQck4Y/OqOhXo4//ZEHquAqlJrZH1Sz3");
        assertEquals("4111 1111 1111 1111", new String(keys.decrypt(sealed, "customers.card_number"), StandardCharsets.UTF_8));
        assertEquals("ysII0AjKcPxYkEkZfybUCCRgZihnQiGJas7uxQvJsBI=",
            Base64.getEncoder().encodeToString(keys.index("4111 1111 1111 1111", "customers.card_number")));
        assertEquals("4111 1111 1111 1111", keys.encryptor().decrypt(Base64.getEncoder().encodeToString(sealed),
            "customers.card_number"), "the Encryptor reads column values too");
    }
}
