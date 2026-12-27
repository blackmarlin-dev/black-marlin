package dev.blackmarlin.data;

import dev.blackmarlin.core.errors.DatabaseException;

/**
 * A database error from Postgres, MySQL or Oracle, with the SQL that caused it in the message. It's
 * a {@link DatabaseException}, so a catch or mapper for that covers MongoDB too.
 */
public class DataException extends DatabaseException {

    private static final long serialVersionUID = 1L;

    /** SQLSTATEs outside class 08 that mean the database can't take work right now. */
    private static final java.util.Set<String> UNAVAILABLE_STATES = java.util.Set.of(
        "53300", // too many connections
        "57P01", // the server is shutting down
        "57P03"  // the server is starting up
    );

    private final boolean poolExhausted;

    public DataException(String message, Throwable cause) {
        this(message, cause, false);
    }

    /** One the pool throws when no connection was free in time. */
    DataException(String message, Throwable cause, boolean poolExhausted) {
        super(message, cause);
        this.poolExhausted = poolExhausted;
    }

    /**
     * The database the driver behind this error talks to: {@code postgres}, {@code mysql} or
     * {@code oracle}, else {@code sql}.
     */
    @Override
    public String store() {
        for (Throwable t = getCause(); t != null; t = t.getCause() == t ? null : t.getCause()) {
            String type = t.getClass().getName();
            if (type.startsWith("org.postgresql.")) {
                return "postgres";
            }
            if (type.startsWith("com.mysql.") || type.startsWith("org.mariadb.")) {
                return "mysql";
            }
            if (type.startsWith("oracle.")) {
                return "oracle";
            }
        }
        return "sql";
    }

    /**
     * True when no connection was free in time, the database couldn't be reached (SQLSTATE class
     * 08, or a refused or timed-out connection), it had too many connections (53300), or it was
     * shutting down or starting up (57P01, 57P03). A wrong password or a failed statement isn't.
     */
    @Override
    public boolean unavailable() {
        if (poolExhausted) {
            return true;
        }
        String state = sqlState();
        if (state != null && (state.startsWith("08") || UNAVAILABLE_STATES.contains(state))) {
            return true;
        }
        for (Throwable t = getCause(); t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.net.ConnectException || t instanceof java.net.SocketTimeoutException
                || t instanceof java.net.UnknownHostException || t instanceof java.sql.SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    /**
     * The SQLSTATE of the database error, such as {@code 23505} for a unique violation, or null
     * when the error didn't come from the database.
     *
     * @return the code, or null
     */
    public String sqlState() {
        return getCause() instanceof java.sql.SQLException sql ? sql.getSQLState() : null;
    }

    /**
     * The constraint a violation names, read from the database's message, or null.
     *
     * @return the constraint name, or null
     */
    public String constraint() {
        if (getCause() == null || getCause().getMessage() == null) {
            return null;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("constraint \"([^\"]+)\"").matcher(getCause().getMessage());
        return m.find() ? m.group(1) : null;
    }
}
