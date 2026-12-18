package dev.blackmarlin.core.http;

import dev.blackmarlin.core.query.QueryLog;
import java.time.Duration;
import java.time.Instant;

/**
 * A request whose response is ready, as {@link HttpPipeline#observe} observers see it.
 *
 * @param method  the HTTP method as sent
 * @param path    the path, without the query string
 * @param status  the response status
 * @param time    from receiving the request to the response being ready
 * @param queries the SQL it ran
 * @param at      when it finished
 */
public record CompletedRequest(String method, String path, int status, Duration time, QueryLog queries, Instant at) {
}
