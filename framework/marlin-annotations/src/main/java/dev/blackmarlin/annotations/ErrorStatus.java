package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * What an exception answers when it's thrown out of a route or an rpc, so domain code needn't
 * extend {@code HttpStatusException}:
 *
 * <pre>{@code
 * @ErrorStatus(value = 404, title = "Order not found")
 * public class OrderNotFound extends RuntimeException { ... }
 * }</pre>
 *
 * <p>A route answers a problem with this status and title, and the exception's message as the
 * {@code detail} in every profile, since marking the class says its messages are safe to show. An
 * rpc answers the gRPC code for the status. Subclasses answer the same, unless they're marked
 * themselves; an {@code ErrorMapper} for the class wins over this annotation.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface ErrorStatus {

    /** The HTTP status, from 400 to 599, for example 404. */
    int value();

    /** The problem's {@code title}; empty for the status's reason, such as "Not Found". */
    String title() default "";

    /** The problem's {@code type}, a URI naming the kind of error; empty for {@code about:blank}. */
    String type() default "";

    /**
     * Whether Kafka consumers and queue workers try again after this exception. False sends an
     * event to the dead-letter topic, or fails a job, at once, as {@link NotRetryable} does.
     */
    boolean retry() default true;
}
