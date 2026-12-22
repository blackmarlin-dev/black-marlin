package dev.blackmarlin.core.http;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * What {@code @RateLimit} adds to a route or an rpc: at most {@code requests} per {@code window}
 * for each caller, counted with a sliding window. Past the limit a route answers 429 with
 * {@code Retry-After}, and an rpc {@code RESOURCE_EXHAUSTED}. Every route response carries
 * {@code RateLimit-Limit}, {@code RateLimit-Remaining} and {@code RateLimit-Reset} (seconds until
 * the current window ends).
 *
 * <p>Refused requests count too, so a client that retries at once stays refused: it should wait
 * for {@code Retry-After}. The first refusal of a burst is recorded as a
 * {@code rate-limit.exceeded} audit event.
 */
public final class RateLimitInterceptor implements Interceptor {

    public static final String LIMIT_HEADER = "RateLimit-Limit";
    public static final String REMAINING_HEADER = "RateLimit-Remaining";
    public static final String RESET_HEADER = "RateLimit-Reset";

    /** Whose requests share a count; mirrors {@code @RateLimit.By}. */
    public enum By {
        /** The signed-in caller's subject, or the client address for anonymous requests. */
        CALLER,
        /** The client address. */
        IP,
        /** Everyone calling the route. */
        ROUTE
    }

    private final Supplier<RateLimitStore> store;
    private final long requests;
    private final Duration window;
    private final By by;

    /**
     * Creates the interceptor; generated wiring does this for each {@code @RateLimit} route.
     *
     * @param store    the store, looked up per request so the app can set it before listening
     * @param requests requests allowed per window, at least 1
     * @param window   the window, at least a second
     * @param by       whose requests share a count
     */
    public RateLimitInterceptor(Supplier<RateLimitStore> store, long requests, Duration window, By by) {
        if (requests < 1) {
            throw new IllegalArgumentException("@RateLimit requests must be at least 1, not " + requests);
        }
        if (window.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("@RateLimit per must be at least a second (PT1S), not " + window);
        }
        this.store = store;
        this.requests = requests;
        this.window = window;
        this.by = by;
    }

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        Context ctx = invocation.context();
        boolean http = invocation.type() == Invocation.Type.HTTP;
        String target = target(invocation);
        String key = target + "\n" + scope(ctx);
        RateLimitStore.Counts counts = store.get().hit(key, window);

        long length = window.toMillis();
        long elapsed = Math.min(counts.elapsed().toMillis(), length);
        double estimate = counts.previous() * (double) (length - elapsed) / length + counts.current();
        if (http) {
            ctx.header(LIMIT_HEADER, Long.toString(requests));
            ctx.header(REMAINING_HEADER, Long.toString(Math.max(0, (long) Math.floor(requests - estimate))));
            ctx.header(RESET_HEADER, Long.toString(seconds(length - elapsed)));
        }
        if (estimate > requests) {
            long wait = seconds(retryAfterMillis(requests, counts.current(), counts.previous(), elapsed, length));
            if (estimate - 1 <= requests) {
                // Only the first refusal in a burst: a client hammering the route doesn't flood the audit log.
                dev.blackmarlin.core.audit.Audit.denied("rate-limit.exceeded", null, java.util.Map.of(
                    "limit", requests + " per " + describe(window), "by", by.name().toLowerCase(java.util.Locale.ROOT)));
            }
            if (http) {
                ctx.header("Retry-After", Long.toString(wait));
            }
            throw new HttpStatusException(429, "Too many requests: " + target + " allows " + requests + " per "
                + describe(window) + ". Retry after " + wait + (wait == 1 ? " second." : " seconds."));
        }
        return invocation.proceed();
    }

    /** What's limited: {@code GET /orders/{id}} for a route, {@code shop.Orders/Place} for an rpc. */
    private static String target(Invocation invocation) {
        return switch (invocation.type()) {
            case HTTP -> invocation.route().method() + " " + invocation.route().path();
            // A gRPC call runs as a request to /<full method name>.
            case GRPC -> invocation.context().path().substring(1);
            case EVENT -> invocation.handler();
        };
    }

    private String scope(Context ctx) {
        return switch (by) {
            case ROUTE -> "*";
            case IP -> "ip:" + ctx.clientAddress();
            case CALLER -> {
                Object subject = ctx.attribute(Context.SUBJECT);
                yield subject == null ? "ip:" + ctx.clientAddress() : "sub:" + subject;
            }
        };
    }

    /**
     * How long until one more request would be allowed, if none arrive meanwhile.
     *
     * @param limit    the requests allowed per window
     * @param current  requests in this window, including the refused one
     * @param previous requests in the previous window
     * @param elapsed  milliseconds into this window
     * @param length   the window length in milliseconds
     * @return milliseconds to wait
     */
    static long retryAfterMillis(long limit, long current, long previous, long elapsed, long length) {
        long rest = length - elapsed;
        if (current + 1 <= limit && previous > 0) {
            // Still in this window, once enough of the previous window has slid out.
            double t = rest - (double) (limit - current - 1) * length / previous;
            return Math.max(0, (long) Math.ceil(t));
        }
        // In the next window, this window's count becomes the previous one.
        double into = current == 0 ? 0 : length - (double) (limit - 1) * length / current;
        return rest + Math.max(0, (long) Math.ceil(into));
    }

    private static long seconds(long millis) {
        return Math.max(1, (millis + 999) / 1000);
    }

    static String describe(Duration window) {
        long s = window.toSeconds();
        if (s % 86_400 == 0) {
            return s == 86_400 ? "day" : s / 86_400 + " days";
        }
        if (s % 3600 == 0) {
            return s == 3600 ? "hour" : s / 3600 + " hours";
        }
        if (s % 60 == 0) {
            return s == 60 ? "minute" : s / 60 + " minutes";
        }
        return s == 1 ? "second" : s + " seconds";
    }
}
