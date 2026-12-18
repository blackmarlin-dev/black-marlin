package dev.blackmarlin.core.http;

import java.time.Duration;

/**
 * Where {@code @RateLimit} routes count requests. The default, {@link InMemoryRateLimitStore},
 * counts within one instance. Several instances behind a load balancer need a shared store, such
 * as marlin-redis's {@code RedisRateLimitStore}, provided by a module or set with
 * {@code app.rateLimitStore(...)}.
 *
 * <p>Counts are kept per fixed window of {@code window}'s length, starting at multiples of it
 * since the epoch. The limiter weighs the previous window's count by how much of it still
 * overlaps a sliding window ending now, so a burst at a window's edge can't double the limit.
 */
public interface RateLimitStore {

    /**
     * Counts one request against {@code key}, atomically.
     *
     * @param key    who is counted: the route and the caller
     * @param window the window length, at least a second
     * @return the counts after this request
     */
    Counts hit(String key, Duration window);

    /**
     * The counts for a key, including the request just counted.
     *
     * @param current  requests in the current window
     * @param previous requests in the window before it
     * @param elapsed  how far into the current window this request came
     */
    record Counts(long current, long previous, Duration elapsed) {
    }
}
