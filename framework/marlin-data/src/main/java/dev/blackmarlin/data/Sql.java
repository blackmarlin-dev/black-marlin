package dev.blackmarlin.data;

import java.util.List;

/**
 * Parameter values that need more than {@code setObject}. Pass them to {@link Db} like any other
 * parameter.
 */
public final class Sql {

    private Sql() {
    }

    /** A SQL array of {@code type}, such as {@code uuid}, {@code text} or {@code bigint}, for {@code = any(?)}. */
    public static Value array(String type, List<?> values) {
        return new ArrayValue(type, values == null ? null : List.copyOf(values));
    }

    /** A value written as JSON for a {@code jsonb} column, or SQL null. */
    public static Value json(Object value) {
        return new JsonValue(value == null ? null : dev.blackmarlin.core.json.Json.write(value));
    }

    /**
     * A value {@link Db} encrypts as it binds it, with the keys of {@link Encryption}, or SQL null.
     *
     * @param value a {@code String}, {@code byte[]} or {@link #json} value
     * @param where the column, {@code table.column}; a value only decrypts where it was written
     * @return the parameter
     */
    public static Value encrypt(Object value, String where) {
        return new EncryptedValue(value instanceof JsonValue json ? json.json() : value, where);
    }

    /**
     * The blind index of a value, an HMAC {@link Db} computes as it binds it, for
     * {@code @Encrypt(searchable = true)} columns.
     *
     * @param value the plain value
     * @param where the encrypted column, {@code table.column}
     * @return the parameter
     */
    public static Value index(Object value, String where) {
        return new IndexValue(value instanceof JsonValue json ? json.json() : value, where);
    }

    /**
     * {@code value}, or when it's null a null of the Postgres {@code type} ({@code uuid},
     * {@code timestamptz}, {@code text}...), so the driver knows its type. A null without one makes
     * Postgres' driver describe the statement, and from then on every run of it costs an extra
     * round trip to the database (ADR 0046, phase 4). Generated repositories use this for nullable
     * columns; it's worth it in your own SQL on hot paths.
     */
    public static Object typed(Object value, String type) {
        return value != null ? value : new NullValue(type);
    }

    /** A parameter {@link Db} binds specially. */
    public sealed interface Value permits ArrayValue, JsonValue, EncryptedValue, IndexValue, NullValue {
    }

    /** SQL null of a Postgres type. */
    record NullValue(String type) implements Value {
    }

    record EncryptedValue(Object value, String where) implements Value {
        @Override
        public String toString() {
            return "EncryptedValue[" + where + "]";
        }
    }

    record IndexValue(Object value, String where) implements Value {
        @Override
        public String toString() {
            return "IndexValue[" + where + "]";
        }
    }

    record ArrayValue(String type, List<?> values) implements Value {
    }

    record JsonValue(String json) implements Value {
    }
}
