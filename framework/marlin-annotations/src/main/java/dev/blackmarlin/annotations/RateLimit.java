package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Limits how often a route may be called. Past the limit the caller gets 429 with
 * {@code Retry-After}; every response carries {@code RateLimit-Limit},
 * {@code RateLimit-Remaining} and {@code RateLimit-Reset}.
 *
 * <pre>{@code
 * @Post("/sign-in")
 * @Public
 * @RateLimit(requests = 5, per = "PT1M", by = RateLimit.By.IP)
 * public Tokens signIn(@Body SignIn request) { ... }
 * }</pre>
 *
 * <p>On a controller it applies to each route without its own {@code @RateLimit}; each route
 * keeps its own count. Counts live in memory unless a shared {@code RateLimitStore} is provided,
 * such as marlin-redis's, which several instances need.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RateLimit {

    /** How many requests are allowed in each {@link #per()} window. At least 1. */
    int requests();

    /** The window, as an ISO-8601 duration of at least a second, such as {@code PT1M} or {@code PT1H}. */
    String per();

    /** Whose requests are counted together. */
    By by() default By.CALLER;

    /** Whose requests share a count. */
    enum By {
        /** The signed-in caller's subject, or the client address for anonymous requests. */
        CALLER,
        /** The client address, behind {@code marlin.server.trusted-proxies} when those are set. */
        IP,
        /** Everyone: one count for the route. */
        ROUTE
    }
}
