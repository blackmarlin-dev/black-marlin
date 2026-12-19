package dev.blackmarlin.data;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The keys of {@link Encrypt @Encrypt} columns, from {@code marlin.data.encryption}:
 * <pre>
 * marlin.data.encryption:
 *   keys:
 *     k2: ${DATA_KEY_K2}   # 32 random bytes, base64
 *     k1: ${DATA_KEY_K1}   # older keys still decrypt
 *   primary: k2            # new values use it; optional with one key
 *   index-key: ${DATA_INDEX_KEY}   # for @Encrypt(searchable = true)
 * </pre>
 * Each value is AES-256-GCM with a random nonce, stored as {@code 1 | key id | nonce | ciphertext
 * and tag}, with the column's {@code table.column} as associated data. {@link Db} encrypts values
 * as it binds them and decrypts while it maps rows, so generated code never holds a key.
 *
 * <p>To rotate: add a key, make it primary, then run {@link #reencrypt} until no row uses the old
 * one, and remove it.
 */
public final class Encryption {

    /** The keys of the {@code Db} mapping rows on this thread. */
    static final ScopedValue<Encryption> CURRENT = ScopedValue.newInstance();

    private static final String PREFIX = "marlin.data.encryption.";
    private static final byte FORMAT = 1;
    private static final int NONCE = 12;
    private static final int TAG_BITS = 128;
    private static final int BATCH = 500;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, SecretKey> keys;
    private final String primary;
    private final SecretKey indexKey;

    private Encryption(Map<String, SecretKey> keys, String primary, SecretKey indexKey) {
        this.keys = Map.copyOf(keys);
        this.primary = primary;
        this.indexKey = indexKey;
    }

    /**
     * Keys given in code, such as in tests.
     *
     * @param keys     key ids and 32-byte keys
     * @param primary  the id new values use
     * @param indexKey the 32-byte blind index key, or null without searchable columns
     * @return the keys
     */
    public static Encryption of(Map<String, byte[]> keys, String primary, byte[] indexKey) {
        Map<String, SecretKey> parsed = new LinkedHashMap<>();
        keys.forEach((id, key) -> parsed.put(checkId(id), aes(key, "key " + id)));
        if (!parsed.containsKey(primary)) {
            throw new IllegalArgumentException("The primary key " + primary + " isn't one of " + parsed.keySet() + ".");
        }
        return new Encryption(parsed, primary, indexKey == null ? null : new SecretKeySpec(length(indexKey, "the index key"),
            "HmacSHA256"));
    }

    /**
     * New random keys, for tests: values written with them can't be read after the JVM exits.
     *
     * @return the keys
     */
    public static Encryption random() {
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
     * The keys in {@code marlin.data.encryption}. Without any, the test profile gets random keys
     * and other profiles none.
     *
     * @param config the app's config
     * @return the keys, or empty when none are set
     * @throws ConfigException when a key isn't 32 bytes of base64, or the primary isn't listed
     */
    public static Optional<Encryption> fromConfig(Config config) {
        Map<String, SecretKey> keys = new LinkedHashMap<>();
        for (String key : config.keys()) {
            if (key.startsWith(PREFIX + "keys.")) {
                String id = key.substring((PREFIX + "keys.").length());
                String value = config.get(key).orElseThrow(() -> new ConfigException(key + " is empty. Set it to a key:"
                    + " `marlin secrets set " + key + " --generate`, or remove it."));
                keys.put(checkId(id), aes(decode(value, key), key));
            }
        }
        if (keys.isEmpty()) {
            return config.hasProfile("test") ? Optional.of(random()) : Optional.empty();
        }
        String primary = config.get(PREFIX + "primary").map(String::strip).orElseGet(() -> {
            if (keys.size() > 1) {
                throw new ConfigException("marlin.data.encryption has " + keys.size() + " keys (" + String.join(", ", keys.keySet())
                    + ") but no primary. Set marlin.data.encryption.primary to the one new values use, usually the newest.");
            }
            return keys.keySet().iterator().next();
        });
        if (!keys.containsKey(primary)) {
            throw new ConfigException("marlin.data.encryption.primary is " + primary + ", which isn't under"
                + " marlin.data.encryption.keys (" + String.join(", ", keys.keySet()) + "). Add the key, or fix the name.");
        }
        SecretKey index = config.get(PREFIX + "index-key")
            .map(v -> (SecretKey) new SecretKeySpec(decode(v, PREFIX + "index-key"), "HmacSHA256")).orElse(null);
        return Optional.of(new Encryption(keys, primary, index));
    }

    /**
     * The message for an app that encrypts columns but has no keys.
     *
     * @param entity the entity with {@code @Encrypt} components
     * @return the exception
     */
    static ConfigException missing(String entity) {
        return new ConfigException(entity + " has @Encrypt components, but marlin.data.encryption has no keys. Make one with"
            + " `marlin secrets set marlin.data.encryption.keys.k1 --generate --profile <profile>`, or set"
            + " marlin.data.encryption.keys.k1 to 32 random bytes in base64 from your secret store.");
    }

    /** The id of the key new values use. */
    public String primary() {
        return primary;
    }

    /** Whether searchable columns can be indexed. */
    boolean indexes() {
        return indexKey != null;
    }

    // ---------------------------------------------------------------- values

    byte[] encrypt(Object value, String where) {
        byte[] plain = plain(value, where);
        byte[] id = primary.getBytes(StandardCharsets.US_ASCII);
        byte[] nonce = new byte[NONCE];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(primary), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(where.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plain);
            return ByteBuffer.allocate(2 + id.length + NONCE + sealed.length).put(FORMAT).put((byte) id.length).put(id)
                .put(nonce).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new DataException("Cannot encrypt " + where + ": " + e.getMessage(), e);
        }
    }

    byte[] decrypt(byte[] stored, String where) {
        String id = keyOf(stored, where);
        SecretKey key = keys.get(id);
        if (key == null) {
            throw new DataException(where + " has a value encrypted with key " + id + ", which isn't under"
                + " marlin.data.encryption.keys (" + String.join(", ", keys.keySet()) + "). Add it back until"
                + " Encryption.reencrypt has moved every row to the primary key.", null);
        }
        int start = 2 + id.length();
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, start, NONCE));
            cipher.updateAAD(where.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(stored, start + NONCE, stored.length - start - NONCE);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new DataException("A value in " + where + " doesn't decrypt with key " + id + ": it was changed, copied from"
                + " another column, or written with a different key under the same id. Restore it, or check"
                + " marlin.data.encryption.keys." + id + ".", e);
        } catch (GeneralSecurityException e) {
            throw new DataException("Cannot decrypt " + where + ": " + e.getMessage(), e);
        }
    }

    byte[] index(Object value, String where) {
        if (indexKey == null) {
            throw new ConfigException(where + " is @Encrypt(searchable = true), but marlin.data.encryption.index-key isn't set."
                + " Make one with `marlin secrets set marlin.data.encryption.index-key --generate --profile <profile>`.");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(indexKey);
            // The column is part of the input, so equal values in two columns don't share an index.
            mac.update(where.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return mac.doFinal(plain(value, where));
        } catch (GeneralSecurityException e) {
            throw new DataException("Cannot index " + where + ": " + e.getMessage(), e);
        }
    }

    /** The id of the key a stored value was encrypted with. */
    static String keyOf(byte[] stored, String where) {
        if (stored.length < 2 + NONCE + 16 || stored[0] != FORMAT || stored.length < 2 + stored[1] + NONCE + 16) {
            throw new DataException("A value in " + where + " isn't one @Encrypt wrote. If the column held plain values"
                + " before, encrypt them with Encryption.encryptExisting.", null);
        }
        return new String(stored, 2, stored[1], StandardCharsets.US_ASCII);
    }

    private static byte[] plain(Object value, String where) {
        return switch (value) {
            case String text -> text.getBytes(StandardCharsets.UTF_8);
            case byte[] bytes -> bytes;
            default -> throw new DataException("Can't encrypt a " + value.getClass().getName() + " for " + where
                + "; @Encrypt takes a String, byte[] or @Json value.", null);
        };
    }

    // ---------------------------------------------------------------- rewriting rows

    /**
     * The encrypted columns of a table, as the generated {@code Customer_.ENCRYPTED} lists them.
     *
     * @param table    the table
     * @param idColumn its primary key column
     * @param fields   the encrypted columns
     */
    public record Encrypted(String table, String idColumn, List<Field> fields) {
        public Encrypted {
            fields = List.copyOf(fields);
        }
    }

    /**
     * One encrypted column.
     *
     * @param column the column
     * @param index  its blind index column, or null when it isn't searchable
     */
    public record Field(String column, String index) {
    }

    /**
     * Moves every value of the table's encrypted columns that another key wrote to the primary key,
     * in batches by id. Run it after making a new key primary; when it returns 0, the old keys can
     * go. Rows written meanwhile already use the primary key; a row changed during a batch is left
     * for the next run.
     *
     * @param db      the database
     * @param columns the table's encrypted columns, such as {@code Customer_.ENCRYPTED}
     * @return how many values were rewritten
     */
    public static int reencrypt(Db db, Encrypted columns) {
        Encryption keys = db.encryption().orElseThrow(() -> missing(columns.table()));
        int rewritten = 0;
        for (Field field : columns.fields()) {
            String where = columns.table() + "." + field.column();
            rewritten += eachRow(db, columns, field.column(), (id, stored) -> {
                if (keyOf(stored, where).equals(keys.primary())) {
                    return 0;
                }
                byte[] moved = keys.encrypt(keys.decrypt(stored, where), where);
                return db.update("update " + columns.table() + " set " + field.column() + " = ? where " + columns.idColumn()
                    + " = ? and " + field.column() + " = ?", moved, id, stored);
            });
        }
        return rewritten;
    }

    /**
     * Rewrites the blind index of every searchable column, after {@code index-key} changed.
     * Searches miss rows until it finishes.
     *
     * @param db      the database
     * @param columns the table's encrypted columns
     * @return how many index values were written
     */
    public static int reindex(Db db, Encrypted columns) {
        Encryption keys = db.encryption().orElseThrow(() -> missing(columns.table()));
        int written = 0;
        for (Field field : columns.fields()) {
            if (field.index() == null) {
                continue;
            }
            String where = columns.table() + "." + field.column();
            written += eachRow(db, columns, field.column(), (id, stored) -> db.update("update " + columns.table() + " set "
                + field.index() + " = ? where " + columns.idColumn() + " = ? and " + field.column() + " = ?",
                keys.index(keys.decrypt(stored, where), where), id, stored));
        }
        return written;
    }

    /**
     * Encrypts a plain {@code text} column into its encrypted one, for rows where the encrypted
     * column is still null: the step between adding the {@code bytea} column and dropping the old
     * one.
     *
     * @param db      the database
     * @param columns the table's encrypted columns
     * @param from    the plain text column
     * @param to      the encrypted column, one of {@code columns}
     * @return how many rows were encrypted
     */
    public static int encryptExisting(Db db, Encrypted columns, String from, String to) {
        Encryption keys = db.encryption().orElseThrow(() -> missing(columns.table()));
        Field field = columns.fields().stream().filter(f -> f.column().equals(to)).findFirst().orElseThrow(() ->
            new IllegalArgumentException(to + " isn't an encrypted column of " + columns.table() + ": "
                + columns.fields().stream().map(Field::column).toList()));
        String where = columns.table() + "." + to;
        String set = to + " = ?" + (field.index() == null ? "" : ", " + field.index() + " = ?");
        int done = 0;
        while (true) {
            List<Object[]> rows = db.query("select " + columns.idColumn() + ", " + from + " from " + columns.table() + " where "
                + to + " is null and " + from + " is not null order by " + columns.idColumn() + " limit " + BATCH,
                row -> new Object[] {row.getObject(1), row.getString(2)});
            if (rows.isEmpty()) {
                return done;
            }
            for (Object[] row : rows) {
                List<Object> params = new ArrayList<>();
                params.add(keys.encrypt(row[1], where));
                if (field.index() != null) {
                    params.add(keys.index(row[1], where));
                }
                params.add(row[0]);
                done += db.update("update " + columns.table() + " set " + set + " where " + columns.idColumn() + " = ? and "
                    + to + " is null", params.toArray());
            }
        }
    }

    private interface RowWork {
        int apply(Object id, byte[] stored);
    }

    private static int eachRow(Db db, Encrypted columns, String column, RowWork work) {
        int count = 0;
        Object after = null;
        while (true) {
            String sql = "select " + columns.idColumn() + ", " + column + " from " + columns.table()
                + " where " + column + " is not null" + (after == null ? "" : " and " + columns.idColumn() + " > ?")
                + " order by " + columns.idColumn() + " limit " + BATCH;
            List<Object[]> rows = after == null
                ? db.query(sql, row -> new Object[] {row.getObject(1), row.getBytes(2)})
                : db.query(sql, row -> new Object[] {row.getObject(1), row.getBytes(2)}, after);
            for (Object[] row : rows) {
                count += work.apply(row[0], (byte[]) row[1]);
            }
            if (rows.size() < BATCH) {
                return count;
            }
            after = rows.getLast()[0];
        }
    }

    // ---------------------------------------------------------------- keys

    private static String checkId(String id) {
        if (!id.matches("[A-Za-z0-9_-]{1,32}")) {
            throw new ConfigException("marlin.data.encryption.keys." + id + ": a key id is 1 to 32 letters, digits, - or _,"
                + " such as k1 or 2026-12.");
        }
        return id;
    }

    private static byte[] decode(String value, String key) {
        try {
            return length(Base64.getDecoder().decode(value.strip()), key);
        } catch (IllegalArgumentException e) {
            throw new ConfigException(key + " isn't base64. Make a key with `marlin secrets set " + key + " --generate`.", e);
        }
    }

    private static byte[] length(byte[] key, String what) {
        if (key.length != 32) {
            throw new ConfigException(what + " is " + key.length + " bytes; keys are 32 random bytes (AES-256). Make one with"
                + " `marlin secrets set " + (what.startsWith("marlin.") ? what : "marlin.data.encryption.keys.k1")
                + " --generate`.");
        }
        return key;
    }

    private static SecretKey aes(byte[] key, String what) {
        return new SecretKeySpec(length(key, what), "AES");
    }

    /** The keys of the {@code Db} mapping rows here, for generated row mappers. */
    static Encryption current(String where) {
        if (!CURRENT.isBound()) {
            throw new DataException("Reading the encrypted column " + where + " needs the Db's keys, but the row isn't being"
                + " mapped by a Db query. Read it through a repository or Db.query.", null);
        }
        return CURRENT.get();
    }
}
