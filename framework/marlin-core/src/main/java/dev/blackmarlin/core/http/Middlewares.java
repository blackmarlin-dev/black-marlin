package dev.blackmarlin.core.http;

/** Ready-made middleware. */
public final class Middlewares {

    /** Request attribute holding the {@link System#nanoTime()} at which logging started. */
    static final String LOG_REQUEST_SINCE = "marlin.requestLogger.since";

    private Middlewares() {
    }

    /**
     * Logs each request once its response is final, errors included, as a
     * {@link dev.blackmarlin.core.log.RequestLog} on the {@code dev.blackmarlin.requests} logger.
     * With marlin-logging that's a coloured line such as {@code GET /users/1  200  3 ms}; other
     * backends print {@code GET /users/1 -> 200 (3 ms)}.
     *
     * <p>Add it first, so it times the other middleware too.
     *
     * @return the middleware
     */
    public static Middleware requestLogger() {
        return REQUEST_LOGGER;
    }

    /** One instance, so MarlinApp can put CORS right after it. */
    public static final Middleware REQUEST_LOGGER = (ctx, next) -> {
        ctx.attribute(LOG_REQUEST_SINCE, System.nanoTime());
        next.run();
    };

    /** Starts a CORS middleware builder. */
    public static Cors.Builder cors() {
        return Cors.builder();
    }
}
