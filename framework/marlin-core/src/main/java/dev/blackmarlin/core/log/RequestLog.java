package dev.blackmarlin.core.log;

/**
 * One finished request, as {@code Middlewares.requestLogger()} reports it to the
 * {@code dev.blackmarlin.requests} logger.
 *
 * <p>It's logged as an object rather than a string so marlin-logging can lay it out in columns.
 * Other logging backends print {@link #toString()}: {@code GET /users/1 -> 200 (3 ms)}.
 *
 * @param method        the request method as sent, for example {@code GET}
 * @param path          the decoded request path
 * @param status        the status code sent to the client
 * @param durationNanos time from the logger middleware to the end of error handling
 * @param detail        the problem detail of a 4xx response, or {@code null}
 * @param requestId     the request's id, also sent as the {@code X-Request-Id} header
 */
public record RequestLog(String method, String path, int status, long durationNanos, String detail,
                         String requestId) {

    @Override
    public String toString() {
        String line = method + " " + path + " -> " + status + " (" + durationNanos / 1_000_000 + " ms)";
        if (detail != null) {
            line += ": " + detail;
        }
        return status >= 500 ? line + " [request " + requestId + "]" : line;
    }
}
