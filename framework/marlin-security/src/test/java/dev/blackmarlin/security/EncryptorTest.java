package dev.blackmarlin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Encryptor: sealing with associated data, rotation, lookup hashes and the marlin.encryption keys. */
class EncryptorTest {

    private static final byte[] K1 = Encryptor.generate();
    private static final byte[] K2 = Encryptor.generate();

    private static Config load(Path dir, String... args) {
        return Config.load(dir, args, Map.of(), EncryptorTest.class.getClassLoader());
    }

    @Test
    void valuesOnlyDecryptWithTheirAssociatedData() {
        Encryptor encryptor = Encryptor.of(Map.of("k1", K1), "k1", Encryptor.generate());
        String sealed = encryptor.encrypt("4111 1111 1111 1111", "payments.card");
        assertNotEquals(sealed, encryptor.encrypt("4111 1111 1111 1111", "payments.card"), "a new nonce each time");
        assertEquals("4111 1111 1111 1111", encryptor.decrypt(sealed, "payments.card"));
        EncryptionException moved = assertThrows(EncryptionException.class, () -> encryptor.decrypt(sealed, "payments.pin"));
        assertTrue(moved.getMessage().contains("A value of payments.pin doesn't decrypt with key k1: it was changed, copied"
            + " from another field"), moved.getMessage());
        EncryptionException plain = assertThrows(EncryptionException.class, () -> encryptor.decrypt("hello", "payments.card"));
        assertTrue(plain.getMessage().contains("isn't one Encryptor wrote"), plain.getMessage());
    }

    @Test
    void oldKeysDecryptUntilTheyAreRemoved() {
        Encryptor before = Encryptor.of(Map.of("k1", K1), "k1", null);
        Encryptor during = Encryptor.of(Map.of("k1", K1, "k2", K2), "k2", null);
        Encryptor after = Encryptor.of(Map.of("k2", K2), "k2", null);
        byte[] old = before.encrypt(new byte[] {1, 2, 3}, "files.body");
        assertEquals("k1", Encryptor.keyOf(old, "files.body"));
        assertEquals("k2", Encryptor.keyOf(during.encrypt(new byte[] {1}, "files.body"), "files.body"), "new values use k2");
        assertEquals(3, during.decrypt(old, "files.body").length);
        EncryptionException gone = assertThrows(EncryptionException.class, () -> after.decrypt(old, "files.body"));
        assertTrue(gone.getMessage().contains("encrypted with key k1, which isn't under marlin.encryption.keys (k2). Add it"
            + " back"), gone.getMessage());
    }

    @Test
    void lookupHashesAreStablePerFieldAndNeedTheIndexKey() {
        byte[] indexKey = Encryptor.generate();
        Encryptor encryptor = Encryptor.of(Map.of("k1", K1), "k1", indexKey);
        assertEquals(encryptor.index("GB-1", "customers.tax_id"), Encryptor.of(Map.of("k2", K2), "k2", indexKey)
            .index("GB-1", "customers.tax_id"), "the hash depends on the index key, not the encryption key");
        assertNotEquals(encryptor.index("GB-1", "customers.tax_id"), encryptor.index("GB-1", "suppliers.tax_id"));
        ConfigException none = assertThrows(ConfigException.class, () -> Encryptor.of(Map.of("k1", K1), "k1", null)
            .index("GB-1", "customers.tax_id"));
        assertTrue(none.getMessage().contains("marlin.encryption.index-key isn't set. Make one with `marlin secrets set"
            + " marlin.encryption.index-key --generate --profile <profile>`"), none.getMessage());
    }

    @Test
    void keysComeFromMarlinEncryption(@TempDir Path dir) {
        String k1 = Base64.getEncoder().encodeToString(K1);
        String k2 = Base64.getEncoder().encodeToString(K2);
        Encryptor encryptor = Encryptor.fromConfig(load(dir, "--marlin.encryption.keys.k1=" + k1,
            "--marlin.encryption.keys.k2=" + k2, "--marlin.encryption.primary=k2")).orElseThrow();
        assertEquals("k2", encryptor.primary());
        assertEquals("marlin.encryption", encryptor.settings());
        assertTrue(Encryptor.fromConfig(load(dir)).isEmpty(), "no keys outside the test profile");
        ConfigException none = assertThrows(ConfigException.class, () -> Encryptor.require(load(dir)));
        assertTrue(none.getMessage().startsWith("marlin.encryption has no keys. Make one with `marlin secrets set"
            + " marlin.encryption.keys.k1 --generate --profile <profile>`"), none.getMessage());
        assertTrue(Encryptor.fromConfig(load(dir, "--profile=test")).isPresent(), "random keys in tests");

        Encryptor old = Encryptor.fromConfig(load(dir, "--marlin.data.encryption.keys.k1=" + k1)).orElseThrow();
        assertEquals("marlin.data.encryption", old.settings(), "the old name still works");
        assertEquals("x", encryptor.decrypt(old.encrypt("x", "a.b"), "a.b"), "k1 is the same key under either name");

        ConfigException shortKey = assertThrows(ConfigException.class, () -> Encryptor.fromConfig(load(dir,
            "--marlin.encryption.keys.k1=" + Base64.getEncoder().encodeToString(new byte[16]))));
        assertTrue(shortKey.getMessage().contains("is 16 bytes; keys are 32 random bytes (AES-256). Make one with `marlin"
            + " secrets set marlin.encryption.keys.k1 --generate`"), shortKey.getMessage());
        ConfigException badId = assertThrows(ConfigException.class, () -> Encryptor.fromConfig(load(dir,
            "--marlin.encryption.keys.k.1=" + k1)));
        assertTrue(badId.getMessage().contains("a key id is 1 to 32 letters, digits, - or _"), badId.getMessage());
    }

    @Test
    void valuesWrittenByMarlinDataBeforeTheMoveStillDecrypt() {
        byte[] k1 = new byte[32];
        byte[] indexKey = new byte[32];
        for (int i = 0; i < 32; i++) {
            k1[i] = (byte) i;
            indexKey[i] = (byte) (100 + i);
        }
        Encryptor encryptor = Encryptor.of(Map.of("k1", k1), "k1", indexKey);
        assertEquals("4111 1111 1111 1111", encryptor.decrypt(
            "AQJrMZ2tgzdSeKyR1TkPfOztLd+4MzL1SZW8nQck4Y/OqOhXo4//ZEHquAqlJrZH1Sz3", "customers.card_number"));
        assertEquals("ysII0AjKcPxYkEkZfybUCCRgZihnQiGJas7uxQvJsBI=",
            encryptor.index("4111 1111 1111 1111", "customers.card_number"));
    }
}
