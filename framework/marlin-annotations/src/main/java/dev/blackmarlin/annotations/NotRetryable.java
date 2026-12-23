package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Says trying again can't help, such as an event about an order that was deleted. Thrown out of
 * a Kafka {@code @Consumer}, the event goes to the dead-letter topic at once; out of a queue
 * {@code @Worker}, the job fails at once. Either way the remaining attempts are skipped.
 * Subclasses are the same.
 *
 * <pre>{@code
 * @NotRetryable
 * public class OrderGone extends RuntimeException { ... }
 * }</pre>
 *
 * <p>A status doesn't decide this on its own: a 404 from a downstream call can be worth retrying
 * in a consumer. {@code @ErrorStatus(retry = false)} says the same as this annotation.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface NotRetryable {
}
