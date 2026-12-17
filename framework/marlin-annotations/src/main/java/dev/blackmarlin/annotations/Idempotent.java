package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Makes a route safe to retry: a request repeated with the same {@code Idempotency-Key} header
 * gets the first response back instead of running the handler again. Use it where running twice
 * would do harm, such as taking a payment.
 *
 * <pre>{@code
 * @Post
 * @Idempotent
 * public Payment charge(@Body ChargeRequest request) { ... }
 * }</pre>
 *
 * <p>A retry with the same key and a different body gets 422; a retry while the first request is
 * still running gets 409. Failed requests (exceptions and 5xx) aren't stored, so they can be
 * retried with the same key.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Idempotent {

    /** Whether a request without an {@code Idempotency-Key} header is rejected with 400. */
    boolean required() default true;

    /** How long a response is kept for retries, as an ISO-8601 duration such as {@code PT24H}. */
    String ttl() default "PT24H";
}
