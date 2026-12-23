package dev.blackmarlin.security;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticated encryption for any value, with keys from {@code marlin.encryption} (ADR 0053):
 * <pre>
 * marlin.encryption:
 *   keys:
 *     k2: ${ENCRYPTION_KEY_K2}   # 32 random bytes, base64
 *     k1: ${ENCRYPTION_KEY_K1}   # older keys still decrypt
 *   primary: k2                  # new values use it; optional with one key
 *   index-key: ${ENCRYPTION_INDEX_KEY}   # for index(...), exact-match lookups
 * </pre>
 *
 * <pre>{@code
 * String sealed = encryptor.encrypt("4111 1111 1111 1111", "payments.card");
 * String card = encryptor.decrypt(sealed, "payments.card");
 * String lookup = encryptor.index("4111 1111 1111 1111", "payments.card");
 * }</pre>
 *
 * <p>Each value is AES-256-GCM with a random nonce, stored as {@code 1 | key id | nonce |
 * ciphertext and tag}; strings are that, in base64. The second argument is associated data: a
 * value only decrypts with the same one, so a value copied from one field to another fails
 * instead of reading as the other's. marlin-data's {@code @Encrypt} columns and marlin-mongo's
 * encrypted fields use the same keys and format.
 *
 * <p>To rotate: add a key, make it primary, re-encrypt what the old one wrote, then remove it.
 * {@code marlin.data.encryption}, the settings' earlier name, is read when {@code marlin.encryption}
 * sets no keys.
 */
public final class Encryptor {

    /** Where the keys are configured. */
    public static final String SETTINGS = "marlin.encryption";

    /** The settings' earlier name, still read. */
    public static final String OLD_SETTINGS = "marlin.data.encryption";

    /** The keys to watch for live rotation, under either name. */
    public static final List<String> WATCHED = List.of(SETTINGS + ".*", OLD_SETTINGS + ".*");

    private static final byte FORMAT = 1;
    private static final int NONCE = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, SecretKey> keys;
    private final String primary;
    private final SecretKey indexKey;
    private final String settings;

    private Encryptor(Map<String, SecretKey> keys, String primary, SecretKey indexKey, String settings) {
        this.keys = Map.copyOf(keys);
        this.primary = primary;
        this.indexKey = indexKey;
        this.settings = settings;
    }

    /**
     * Keys given in code, such as in tests.
     *
     * @param keys     key ids and 32-byte keys
     * @param primary  the id new values use
     * @param indexKey the 32-byte key for {@link #index}, or null without lookups
     * @return the encryptor
     */
    public static Encryptor of(Map<String, byte[]> keys, String primary, byte[] indexKey) {
        Map<String, SecretKey> parsed = new LinkedHashMap<>();
        keys.forEach((id, key) -> parsed.put(checkId(id, SETTINGS), aes(key, "key " + id, SETTINGS)));
        if (!parsed.containsKey(primary)) {
            throw new IllegalArgumentException("The primary key " + primary + " isn't one of " + parsed.keySet() + ".");
        }
        return new Encryptor(parsed, primary, indexKey == null ? null
            : new SecretKeySpec(length(indexKey, "the index key", SETTINGS), "HmacSHA256"), SETTINGS);
    }

    /**
     * New random keys, for tests: values written with them can't be read after the JVM exits.
     *
     * @return the encryptor
     */
    public static Encryptor random() {
        return of(Map.of("test", generate()), "test", generate());
    }

    /**
     * 32 random bytes, a new key.
     *
     * @return the key
     */
    public static byte[] generate() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return key;
    }

    /**
     * The keys in {@code marlin.encryption}, or in {@code marlin.data.encryption} when that sets
     * none. Without any, the test profile gets random keys and other profiles none.
     *
     * @param config the app's config
     * @return the encryptor, or empty when no keys are set
     * @throws ConfigException when a key isn't 32 bytes of base64, the primary isn't listed, or
     *                         both names set keys
     */
    public static Optional<Encryptor> fromConfig(Config config) {
        Map<String, SecretKey> current = keys(config, SETTINGS);
        Map<String, SecretKey> old = keys(config, OLD_SETTINGS);
        if (!current.isEmpty() && !old.isEmpty()) {
            throw new ConfigException("Both " + SETTINGS + ".keys and " + OLD_SETTINGS + ".keys are set. Keep one: move the"
                + " keys, primary and index-key to " + SETTINGS + ", its new name.");
        }
        String settings = old.isEmpty() ? SETTINGS : OLD_SETTINGS;
        Map<String, SecretKey> keys = old.isEmpty() ? current : old;
        if (keys.isEmpty()) {
            return config.hasProfile("test") ? Optional.of(random()) : Optional.empty();
        }
        String primary = config.get(settings + ".primary").map(String::strip).orElseGet(() -> {
            if (keys.size() > 1) {
                throw new ConfigException(settings + " has " + keys.size() + " keys (" + String.join(", ", keys.keySet())
                    + ") but no primary. Set " + settings + ".primary to the one new values use, usually the newest.");
            }
            return keys.keySet().iterator().next();
        });
        if (!keys.containsKey(primary)) {
            throw new ConfigException(settings + ".primary is " + primary + ", which isn't under " + settings + ".keys ("
                + String.join(", ", keys.keySet()) + "). Add the key, or fix the name.");
        }
        SecretKey index = config.get(settings + ".index-key")
            .map(v -> (SecretKey) new SecretKeySpec(decode(v, settings + ".index-key", settings), "HmacSHA256")).orElse(null);
        return Optional.of(new Encryptor(keys, primary, index, settings));
    }

    /**
     * {@link #fromConfig}, for an app that can't run without keys, such as in a {@code @Provides}
     * method.
     *
     * @param config the app's config
     * @return the encryptor
     * @throws ConfigException when no keys are set, naming the command that makes one
     */
    public static Encryptor require(Config config) {
        return fromConfig(config).orElseThrow(() -> new ConfigException(SETTINGS + " has no keys. Make one with `marlin"
            + " secrets set " + SETTINGS + ".keys.k1 --generate --profile <profile>`, or set " + SETTINGS + ".keys.k1 to 32"
            + " random bytes in base64 from your secret store."));
    }

    private static Map<String, SecretKey> keys(Config config, String settings) {
        Map<String, SecretKey> keys = new LinkedHashMap<>();
        String prefix = settings + ".keys.";
        for (String key : config.keys()) {
            if (key.startsWith(prefix)) {
                String value = config.get(key).orElseThrow(() -> new ConfigException(key + " is empty. Set it to a key:"
                    + " `marlin secrets set " + key + " --generate`, or remove it."));
                keys.put(checkId(key.substring(prefix.length()), settings), aes(decode(value, key, settings), key, settings));
            }
        }
        return keys;
    }

    /** The id of the key new values use. */
    public String primary() {
        return primary;
    }

    /** The key ids that decrypt. */
    public Set<String> keyIds() {
        return keys.keySet();
    }

    /** Whether {@link #index} has a key. */
    public boolean indexes() {
        return indexKey != null;
    }

    /** Where the keys came from: {@code marlin.encryption}, or its earlier name. For messages. */
    public String settings() {
        return settings;
    }

    // ---------------------------------------------------------------- values

    /**
     * Encrypts {@code plain} with the primary key.
     *
     * @param plain      the value
     * @param associated what the value is, such as {@code payments.card}; decrypting needs the same
     * @return the stored form
     */
    public byte[] encrypt(byte[] plain, String associated) {
        byte[] id = primary.getBytes(StandardCharsets.US_ASCII);
        byte[] nonce = new byte[NONCE];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(primary), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(associated.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plain);
            return ByteBuffer.allocate(2 + id.length + NONCE + sealed.length).put(FORMAT).put((byte) id.length).put(id)
                .put(nonce).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new EncryptionException("Cannot encrypt " + associated + ": " + e.getMessage(), e);
        }
    }

    /**
     * Decrypts what {@link #encrypt(byte[], String)} wrote, with the key it names.
     *
     * @param stored     the stored form
     * @param associated what it was encrypted as
     * @return the value
     * @throws EncryptionException when the key isn't listed, or the value was changed or belongs elsewhere
     */
    public byte[] decrypt(byte[] stored, String associated) {
        String id = keyOf(stored, associated);
        SecretKey key = keys.get(id);
        if (key == null) {
            throw new EncryptionException(associated + " has a value encrypted with key " + id + ", which isn't under " + settings
                + ".keys (" + String.join(", ", keys.keySet()) + "). Add it back until every value it wrote is re-encrypted"
                + " with the primary key.", null);
        }
        int start = 2 + id.length();
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, start, NONCE));
            cipher.updateAAD(associated.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(stored, start + NONCE, stored.length - start - NONCE);
        } catch (AEADBadTagException e) {
            throw new EncryptionException("A value of " + associated + " doesn't decrypt with key " + id + ": it was changed,"
                + " copied from another field, or written with a different key under the same id. Restore it, or check "
                + settings + ".keys." + id + ".", e);
        } catch (GeneralSecurityException e) {
            throw new EncryptionException("Cannot decrypt " + associated + ": " + e.getMessage(), e);
        }
    }

    /**
     * A keyed hash of {@code value} (HMAC-SHA256), for finding equal values without decrypting:
     * store it beside the encrypted value and compare it. {@code associated} is part of the
     * input, so equal values in two fields don't share a hash.
     *
     * @param value      the value
     * @param associated what the value is
     * @return the hash
     * @throws ConfigException when {@code index-key} isn't set
     */
    public byte[] index(byte[] value, String associated) {
        if (indexKey == null) {
            throw new ConfigException(associated + " needs a lookup hash, but " + settings + ".index-key isn't set. Make one"
                + " with `marlin secrets set " + settings + ".index-key --generate --profile <profile>`.");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(indexKey);
            mac.update(associated.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return mac.doFinal(value);
        } catch (GeneralSecurityException e) {
            throw new EncryptionException("Cannot index " + associated + ": " + e.getMessage(), e);
        }
    }

    /** {@link #encrypt(byte[], String)} for text: the stored form in base64. */
    public String encrypt(String plain, String associated) {
        return Base64.getEncoder().encodeToString(encrypt(plain.getBytes(StandardCharsets.UTF_8), associated));
    }

    /** {@link #decrypt(byte[], String)} for what {@link #encrypt(String, String)} wrote. */
    public String decrypt(String sealed, String associated) {
        byte[] stored;
        try {
            stored = Base64.getDecoder().decode(sealed);
        } catch (IllegalArgumentException e) {
            throw notOurs(associated);
        }
        return new String(decrypt(stored, associated), StandardCharsets.UTF_8);
    }

    /** {@link #index(byte[], String)} for text, in base64. */
    public String index(String value, String associated) {
        return Base64.getEncoder().encodeToString(index(value.getBytes(StandardCharsets.UTF_8), associated));
    }

    /**
     * The id of the key a stored value was encrypted with.
     *
     * @throws EncryptionException when the value isn't one {@link #encrypt} wrote
     */
    public static String keyOf(byte[] stored, String associated) {
        if (stored.length < 2 + NONCE + 16 || stored[0] != FORMAT || stored.length < 2 + stored[1] + NONCE + 16) {
            throw notOurs(associated);
        }
        return new String(stored, 2, stored[1], StandardCharsets.US_ASCII);
    }

    /** Whether {@code stored} looks like a value {@link #encrypt} wrote, without decrypting it. */
    public static boolean isEncrypted(byte[] stored) {
        return stored.length >= 2 + NONCE + 16 && stored[0] == FORMAT && stored.length >= 2 + stored[1] + NONCE + 16;
    }

    private static EncryptionException notOurs(String associated) {
        return new EncryptionException("A value of " + associated + " isn't one Encryptor wrote. If it held plain values"
            + " before, encrypt them first.", null);
    }

    // ---------------------------------------------------------------- keys

    private static String checkId(String id, String settings) {
        if (!id.matches("[A-Za-z0-9_-]{1,32}")) {
            throw new ConfigException(settings + ".keys." + id + ": a key id is 1 to 32 letters, digits, - or _, such as k1 or"
                + " 2026-12.");
        }
        return id;
    }

    private static byte[] decode(String value, String key, String settings) {
        try {
            return length(Base64.getDecoder().decode(value.strip()), key, settings);
        } catch (IllegalArgumentException e) {
            throw new ConfigException(key + " isn't base64. Make a key with `marlin secrets set " + key + " --generate`.", e);
        }
    }

    private static byte[] length(byte[] key, String what, String settings) {
        if (key.length != 32) {
            throw new ConfigException(what + " is " + key.length + " bytes; keys are 32 random bytes (AES-256). Make one with"
                + " `marlin secrets set " + (what.startsWith("marlin.") ? what : settings + ".keys.k1") + " --generate`.");
        }
        return key;
    }

    private static SecretKey aes(byte[] key, String what, String settings) {
        return new SecretKeySpec(length(key, what, settings), "AES");
    }
}
