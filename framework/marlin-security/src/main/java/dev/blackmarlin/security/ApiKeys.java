package dev.blackmarlin.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Makes and hashes API keys. A key is 32 random bytes, base64url, after an optional prefix such
 * as {@code sk_live_} that tells people what the key is for. Show the key once and store its
 * hash; the hash is SHA-256, which is safe for random keys (passwords need Argon2id instead).
 *
 * <p>The hash is {@code sha256:} and the lowercase hex digest, so shell tools give the same value:
 *
 * <pre>
 * KEY=$(openssl rand -hex 32)
 * echo "sha256:$(printf %s "$KEY" | shasum -a 256 | cut -d' ' -f1)"
 * </pre>
 */
public final class ApiKeys {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern HASH = Pattern.compile("sha256:[0-9a-f]{64}");

    /** A new key and its hash. */
    public record NewKey(String key, String hash) {

        @Override
        public String toString() {
            return "NewKey[hash=" + hash + "]";          // keep the key out of logs
        }
    }

    private ApiKeys() {
    }

    /** A new random key with this prefix (may be empty), and its hash. */
    public static NewKey generate(String prefix) {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String key = prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        return new NewKey(key, hash(key));
    }

    /** {@code sha256:<hex>} of the key's UTF-8 bytes. */
    public static String hash(String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    static String requireHash(String hash) {
        if (hash == null || !HASH.matcher(hash).matches()) {
            throw new IllegalArgumentException("Expected an API key hash like sha256:<64 hex digits>, not the key itself."
                + " Store ApiKeys.hash(key) and give the key to the caller once.");
        }
        return hash;
    }
}
