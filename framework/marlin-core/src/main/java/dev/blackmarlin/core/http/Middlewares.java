package dev.blackmarlin.core.http;

/** Ready-made middleware. */
public final class Middlewares {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.requests");

    private Middlewares() {
    }

    /** Logs each request as {@code GET /users/1 -> 200 (3 ms)}. */
    public static Middleware requestLogger() {
        return (ctx, next) -> {
            long start = System.nanoTime();
            try {
                next.run();
            } finally {
                long ms = (System.nanoTime() - start) / 1_000_000;
                LOG.log(System.Logger.Level.INFO, "{0} {1} -> {2} ({3} ms)",
                    ctx.method(), ctx.path(), ctx.statusCode(), ms);
            }
        };
    }

    /** Starts a CORS middleware builder. */
    public static Cors.Builder cors() {
        return Cors.builder();
    }
}
