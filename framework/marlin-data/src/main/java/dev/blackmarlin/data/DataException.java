package dev.blackmarlin.data;

/** A database error, with the SQL that caused it in the message. */
public class DataException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DataException(String message, Throwable cause) {
        super(message, cause);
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
