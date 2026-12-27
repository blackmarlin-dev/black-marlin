package dev.blackmarlin.core.errors;

import java.util.Optional;

/**
 * A database failed: it couldn't be reached, or it refused or failed a statement (ADR 0082). Each
 * store's exception extends it, such as {@code DataException} for Postgres, MySQL and Oracle and
 * {@code MongoDataException} for MongoDB, so one {@code catch} or {@link ErrorMapper} covers every
 * store an app has.
 *
 * <p>Left uncaught in a route, it answers 500, or 503 Service Unavailable with
 * {@code Retry-After} when {@link #unavailable()}. Its message can hold SQL and values, so it's
 * logged and never sent to the client outside dev.
 */
public abstract class DatabaseException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    protected DatabaseException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * The store, such as {@code postgres} or {@code mongodb}.
     *
     * @return the store's name
     */
    public abstract String store();

    /**
     * Whether the database couldn't be reached or had no connection free in time, so the same call
     * may work shortly: a request answers 503 rather than 500.
     *
     * @return true when the database is unavailable
     */
    public abstract boolean unavailable();

    /**
     * The first unavailable database among {@code error} and its causes, such as one an app
     * wrapped in its own exception.
     *
     * @param error what a route, consumer or job threw
     * @return the unavailable database's exception, if there is one
     */
    public static Optional<DatabaseException> unavailableIn(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof DatabaseException db && db.unavailable()) {
                return Optional.of(db);
            }
        }
        return Optional.empty();
    }
}
