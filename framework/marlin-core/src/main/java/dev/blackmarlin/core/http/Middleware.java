package dev.blackmarlin.core.http;

/**
 * Runs around request handling. Call {@code next.run()} to continue; return without calling it
 * to stop the request (after setting a response).
 */
@FunctionalInterface
public interface Middleware {
    void handle(Context ctx, Next next) throws Exception;
}
