package dev.blackmarlin.kafka;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Consumes an {@link Event}. Put it on a public method of a provider; the method takes the event,
 * and optionally an {@link EventContext}. The topic comes from the event's type:
 *
 * <pre>{@code
 * @Consumer
 * public void on(OrderPlaced event) { ... }
 *
 * @Consumer(group = "billing-audit", concurrency = 3)
 * public void audit(OrderEvent event, EventContext context) { ... }
 * }</pre>
 *
 * <p>The offset is committed when the method returns, so an event can arrive more than once:
 * handlers must be safe to repeat. Throwing retries the event, after a backoff, up to
 * {@link #attempts()}; then it goes to the dead-letter topic {@code <topic>.dlt} and the next one
 * runs. An event that can't be read, or breaks its validation annotations, goes there at once.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Consumer {

    /** The consumer group. Empty means {@code marlin.kafka.group-id}, which defaults to {@code app.name}. */
    String group() default "";

    /** How many consumers this instance runs in the group, each on its own virtual thread; 0 runs none here. */
    int concurrency() default 1;

    /** Tries per event before it goes to the dead-letter topic. */
    int attempts() default 3;
}
