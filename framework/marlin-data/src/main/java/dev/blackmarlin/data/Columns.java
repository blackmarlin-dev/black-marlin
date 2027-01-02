package dev.blackmarlin.data;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads column values the JDBC driver doesn't return directly. Generated repositories call these;
 * so can your own row mappers.
 */
public final class Columns {

    private Columns() {
    }

    /** A {@code timestamptz} as an Instant, or null. */
    public static Instant instant(ResultSet row, String column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    /** A text column as an enum constant, or null. A value the enum doesn't have fails with the column named. */
    public static <E extends Enum<E>> E enumValue(ResultSet row, String column, java.util.function.Function<String, E> valueOf)
        throws SQLException {
        String value = row.getString(column);
        if (value == null) {
            return null;
        }
        try {
            return valueOf.apply(value);
        } catch (IllegalArgumentException e) {
            throw new DataException("Column " + column + " holds '" + value + "', which the enum doesn't have. Add the"
                + " constant, or fix the row.", e);
        }
    }

    /** An array column as a list, or null. */
    public static <T> List<T> list(ResultSet row, String column, Class<T> element) throws SQLException {
        Array array = row.getArray(column);
        if (array == null) {
            return null;
        }
        Object[] values = (Object[]) array.getArray();
        List<T> out = new ArrayList<>(values.length);
        for (Object v : values) {
            out.add(element.cast(v));
        }
        return List.copyOf(out);
    }

    /** A {@code jsonb} column read into a type with Jackson, or null. */
    public static <T> T json(ResultSet row, String column, Class<T> type) throws SQLException {
        String value = row.getString(column);
        return value == null ? null : dev.blackmarlin.core.json.Json.read(value, type);
    }

    /** A jsonb column read as a generic type, such as {@code Map<String, Object>} or {@code List<Line>}. */
    public static <T> T json(ResultSet row, String column, tools.jackson.core.type.TypeReference<T> type)
        throws SQLException {
        String value = row.getString(column);
        return value == null ? null : dev.blackmarlin.core.json.Json.read(value, type);
    }

    /** An int column that may be null. */
    public static Integer integer(ResultSet row, String column) throws SQLException {
        int value = row.getInt(column);
        return row.wasNull() ? null : value;
    }

    /** A bigint column that may be null. */
    public static Long longValue(ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    // By position, for queries that return one value per row.

    public static Instant instant(ResultSet row, int column) throws SQLException {
        OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    public static Integer integer(ResultSet row, int column) throws SQLException {
        int value = row.getInt(column);
        return row.wasNull() ? null : value;
    }

    public static Long longValue(ResultSet row, int column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : value;
    }

    public static <E extends Enum<E>> E enumValue(ResultSet row, int column, java.util.function.Function<String, E> valueOf)
        throws SQLException {
        return enumValue(row, row.getMetaData().getColumnLabel(column), valueOf);
    }

    /** An {@code @Encrypt} String column, decrypted with the keys of the Db mapping the row, or null. */
    public static String decryptString(ResultSet row, String column, String where) throws SQLException {
        byte[] plain = decrypt(row, column, where);
        return plain == null ? null : new String(plain, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** An {@code @Encrypt} byte[] column, decrypted, or null. */
    public static byte[] decrypt(ResultSet row, String column, String where) throws SQLException {
        byte[] stored = row.getBytes(column);
        return stored == null ? null : Encryption.current(where).decrypt(stored, where);
    }

    /** An {@code @Encrypt @Json} column, decrypted and read with Jackson, or null. */
    public static <T> T decryptJson(ResultSet row, String column, String where, Class<T> type) throws SQLException {
        String json = decryptString(row, column, where);
        return json == null ? null : dev.blackmarlin.core.json.Json.read(json, type);
    }

    /** {@link #decryptJson(ResultSet, String, String, Class)} for a generic type. */
    public static <T> T decryptJson(ResultSet row, String column, String where,
                                    tools.jackson.core.type.TypeReference<T> type) throws SQLException {
        String json = decryptString(row, column, where);
        return json == null ? null : dev.blackmarlin.core.json.Json.read(json, type);
    }

    /** {@link #decryptString(ResultSet, String, String)} by position. */
    public static String decryptString(ResultSet row, int column, String where) throws SQLException {
        byte[] plain = decrypt(row, column, where);
        return plain == null ? null : new String(plain, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** {@link #decrypt(ResultSet, String, String)} by position. */
    public static byte[] decrypt(ResultSet row, int column, String where) throws SQLException {
        byte[] stored = row.getBytes(column);
        return stored == null ? null : Encryption.current(where).decrypt(stored, where);
    }

    /** {@link #decryptJson(ResultSet, String, String, Class)} by position. */
    public static <T> T decryptJson(ResultSet row, int column, String where, Class<T> type) throws SQLException {
        String json = decryptString(row, column, where);
        return json == null ? null : dev.blackmarlin.core.json.Json.read(json, type);
    }

    /** {@link #decryptJson(ResultSet, int, String, Class)} for a generic type. */
    public static <T> T decryptJson(ResultSet row, int column, String where,
                                    tools.jackson.core.type.TypeReference<T> type) throws SQLException {
        String json = decryptString(row, column, where);
        return json == null ? null : dev.blackmarlin.core.json.Json.read(json, type);
    }
}
