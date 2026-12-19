package dev.blackmarlin.core.http;

import dev.blackmarlin.core.query.QueryLog;
import java.time.Duration;
import java.time.Instant;

/**
 * A request whose response is ready, as {@link HttpPipeline#observe} observers see it.
 *
 * @param method  the HTTP method as sent
 * @param path    the path, without the query string
 * @param route   the matched route's path, like {@code /orders/{id}}, or null when none matched
 * @param internal whether the route is one of Black Marlin's own, like {@code /health} or the Dev UI
 * @param status  the response status
 * @param time    from receiving the request to the response being ready
 * @param queries the SQL it ran
 * @param at      when it finished
 * @param requestId the request id the logs carry, from {@code X-Request-Id} or generated
 */
public record CompletedRequest(String method, String path, String route, boolean internal, int status, Duration time, QueryLog queries, Instant at,
                               String requestId) {

    /** Without a request id. */
    public CompletedRequest(String method, String path, String route, boolean internal, int status, Duration time, QueryLog queries, Instant at) {
        this(method, path, route, internal, status, time, queries, at, null);
    }
}
