package dev.blackmarlin.accounts;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    private final PasswordHasher hasher = PasswordHasher.argon2id();

    @Test
    void hashesInPhcFormatAndVerifies() {
        String hash = hasher.hash("correct horse battery staple");
        assertTrue(hash.startsWith("$argon2id$v=19$m=19456,t=2,p=1$"), hash);
        assertTrue(hasher.verify("correct horse battery staple", hash));
        assertFalse(hasher.verify("correct horse battery stapler", hash));
        assertNotEquals(hash, hasher.hash("correct horse battery staple"), "each hash has its own salt");
    }

    @Test
    void matchesTheArgon2idReferenceOutput() {
        // RFC 9106 test vector inputs, without secret and associated data, checked against Bouncy Castle directly.
        byte[] salt = HexFormat.of().parseHex("02020202020202020202020202020202");
        Argon2BytesGenerator reference = new Argon2BytesGenerator();
        reference.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(19456).withIterations(2).withParallelism(1).withSalt(salt).build());
        byte[] expected = new byte[32];
        reference.generateBytes("password".getBytes(java.nio.charset.StandardCharsets.UTF_8), expected);
        java.util.Base64.Encoder b64 = java.util.Base64.getEncoder().withoutPadding();
        String phc = "$argon2id$v=19$m=19456,t=2,p=1$" + b64.encodeToString(salt) + "$" + b64.encodeToString(expected);
        assertTrue(hasher.verify("password", phc));
    }

    @Test
    void asksForARehashWhenTheSettingsChange() {
        String weak = hasher.hash("pw-12345678");
        assertFalse(hasher.needsRehash(weak));
        assertTrue(PasswordHasher.argon2id(32768, 2, 1).needsRehash(weak));
        assertTrue(hasher.needsRehash("not-a-hash"));
        assertTrue(hasher.needsRehash(null));
    }

    @Test
    void refusesMalformedHashesAndWeakSettings() {
        assertFalse(hasher.verify("pw", "$argon2id$v=19$garbage"));
        assertFalse(hasher.verify("pw", "$2a$10$bcrypt-hash"));
        assertFalse(hasher.verify("pw", "$argon2id$v=19$m=99999999999,t=2,p=1$c2FsdHNhbHRzYWx0$aGFzaA"));
        assertFalse(hasher.verify("pw", null));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PasswordHasher.argon2id(1024, 1, 1));
        assertTrue(e.getMessage().contains("19456"), e.getMessage());
    }

}
