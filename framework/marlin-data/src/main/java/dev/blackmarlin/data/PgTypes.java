package dev.blackmarlin.data;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import org.postgresql.util.PGobject;

/**
 * Parameters with their Postgres types, for Postgres' driver only (Db uses this class only for
 * {@code jdbc:postgresql:} URLs, so other drivers never load it). Each null is sent as the type
 * the driver gives that Java type's values, so a statement looks the same whether a value is null
 * or not: {@code text} as VARCHAR like {@code setString}, {@code bigint} as BIGINT, and the types
 * JDBC has no code for ({@code uuid}, {@code timestamptz}, arrays, {@code jsonb}) by name.
 */
final class PgTypes {

    private PgTypes() {
    }

    static void bindNull(PreparedStatement statement, int index, String type) throws SQLException {
        switch (type) {
            case "text" -> statement.setNull(index, Types.VARCHAR);
            case "integer" -> statement.setNull(index, Types.INTEGER);
            case "bigint" -> statement.setNull(index, Types.BIGINT);
            case "smallint" -> statement.setNull(index, Types.SMALLINT);
            case "double precision" -> statement.setNull(index, Types.DOUBLE);
            case "real" -> statement.setNull(index, Types.REAL);
            case "boolean" -> statement.setNull(index, Types.BOOLEAN);
            case "numeric" -> statement.setNull(index, Types.NUMERIC);
            case "date" -> statement.setNull(index, Types.DATE);
            case "bytea" -> statement.setNull(index, Types.BINARY);
            default -> statement.setObject(index, object(type, null));
        }
    }

    /** A value of a Postgres type the driver reads as text, or null of it. */
    static PGobject object(String type, String value) throws SQLException {
        PGobject object = new PGobject();
        object.setType(type);
        object.setValue(value);
        return object;
    }
}
