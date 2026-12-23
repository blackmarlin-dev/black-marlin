package dev.blackmarlin.data;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.security.EncryptionException;
import dev.blackmarlin.security.Encryptor;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The keys of {@link Encrypt @Encrypt} columns: an {@link Encryptor} with the keys in
 * {@code marlin.encryption} (or its earlier name, {@code marlin.data.encryption}):
 * <pre>
 * marlin.encryption:
 *   keys:
 *     k2: ${ENCRYPTION_KEY_K2}   # 32 random bytes, base64
 *     k1: ${ENCRYPTION_KEY_K1}   # older keys still decrypt
 *   primary: k2                  # new values use it; optional with one key
 *   index-key: ${ENCRYPTION_INDEX_KEY}   # for @Encrypt(searchable = true)
 * </pre>
 * Each value is the {@code Encryptor}'s format, with the column's {@code table.column} as
 * associated data. {@link Db} encrypts values as it binds them and decrypts while it maps rows, so
 * generated code never holds a key.
 *
 * <p>To rotate: add a key, make it primary, then run {@link #reencrypt} until no row uses the old
 * one, and remove it.
 */
public final class Encryption {

    /** The keys of the {@code Db} mapping rows on this thread. */
    static final ScopedValue<Encryption> CURRENT = ScopedValue.newInstance();

    private static final int BATCH = 500;

    private final Encryptor encryptor;

    private Encryption(Encryptor encryptor) {
        this.encryptor = encryptor;
    }

    /**
     * Columns encrypted with the given keys, such as the app's {@code Encryptor}.
     *
     * @param encryptor the keys
     * @return the keys, for {@link Db}
     */
    public static Encryption with(Encryptor encryptor) {
        return new Encryption(encryptor);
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
        return new Encryption(Encryptor.of(keys, primary, indexKey));
    }

    /**
     * New random keys, for tests: values written with them can't be read after the JVM exits.
     *
     * @return the keys
     */
    public static Encryption random() {
        return new Encryption(Encryptor.random());
    }

    /**
     * 32 random bytes, a new key.
     *
     * @return the key
     */
    public static byte[] generate() {
        return Encryptor.generate();
    }

    /**
     * The keys in {@code marlin.encryption}, or {@code marlin.data.encryption}. Without any, the
     * test profile gets random keys and other profiles none.
     *
     * @param config the app's config
     * @return the keys, or empty when none are set
     * @throws ConfigException when a key isn't 32 bytes of base64, or the primary isn't listed
     */
    public static Optional<Encryption> fromConfig(Config config) {
        return Encryptor.fromConfig(config).map(Encryption::new);
    }

    /**
     * The message for an app that encrypts columns but has no keys.
     *
     * @param entity the entity with {@code @Encrypt} components
     * @return the exception
     */
    static ConfigException missing(String entity) {
        return new ConfigException(entity + " has @Encrypt components, but marlin.encryption has no keys. Make one with"
            + " `marlin secrets set marlin.encryption.keys.k1 --generate --profile <profile>`, or set"
            + " marlin.encryption.keys.k1 to 32 random bytes in base64 from your secret store.");
    }

    /** The id of the key new values use. */
    public String primary() {
        return encryptor.primary();
    }

    /** The keys, for encrypting values outside columns. */
    public Encryptor encryptor() {
        return encryptor;
    }

    /** Where the keys are configured, for messages. */
    String settings() {
        return encryptor.settings();
    }

    /** Whether searchable columns can be indexed. */
    boolean indexes() {
        return encryptor.indexes();
    }

    // ---------------------------------------------------------------- values

    byte[] encrypt(Object value, String where) {
        try {
            return encryptor.encrypt(plain(value, where), where);
        } catch (EncryptionException e) {
            throw new DataException(e.getMessage(), e.getCause());
        }
    }

    byte[] decrypt(byte[] stored, String where) {
        String id = keyOf(stored, where);
        if (!encryptor.keyIds().contains(id)) {
            throw new DataException(where + " has a value encrypted with key " + id + ", which isn't under " + settings()
                + ".keys (" + String.join(", ", encryptor.keyIds()) + "). Add it back until Encryption.reencrypt has moved"
                + " every row to the primary key.", null);
        }
        try {
            return encryptor.decrypt(stored, where);
        } catch (EncryptionException e) {
            if (e.getCause() instanceof javax.crypto.AEADBadTagException) {
                throw new DataException("A value in " + where + " doesn't decrypt with key " + id + ": it was changed, copied"
                    + " from another column, or written with a different key under the same id. Restore it, or check "
                    + settings() + ".keys." + id + ".", e.getCause());
            }
            throw new DataException(e.getMessage(), e.getCause());
        }
    }

    byte[] index(Object value, String where) {
        if (!encryptor.indexes()) {
            throw new ConfigException(where + " is @Encrypt(searchable = true), but " + settings() + ".index-key isn't set."
                + " Make one with `marlin secrets set " + settings() + ".index-key --generate --profile <profile>`.");
        }
        try {
            return encryptor.index(plain(value, where), where);
        } catch (EncryptionException e) {
            throw new DataException(e.getMessage(), e.getCause());
        }
    }

    /** The id of the key a stored value was encrypted with. */
    static String keyOf(byte[] stored, String where) {
        if (!Encryptor.isEncrypted(stored)) {
            throw new DataException("A value in " + where + " isn't one @Encrypt wrote. If the column held plain values"
                + " before, encrypt them with Encryption.encryptExisting.", null);
        }
        return Encryptor.keyOf(stored, where);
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

    /** The keys of the {@code Db} mapping rows here, for generated row mappers. */
    static Encryption current(String where) {
        if (!CURRENT.isBound()) {
            throw new DataException("Reading the encrypted column " + where + " needs the Db's keys, but the row isn't being"
                + " mapped by a Db query. Read it through a repository or Db.query.", null);
        }
        return CURRENT.get();
    }
}
