package dev.blackmarlin.events;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a method when an event is emitted with {@link AppEvents#emit}. Put it on a public method of
 * a provider; the method takes the event, a record or a sealed interface over several:
 *
 * <pre>{@code
 * @OnEvent(when = OnEvent.When.AFTER_COMMIT)
 * public void send(OrderPlaced event) { ... }
 * }</pre>
 *
 * <p>The build checks the method and the generated wiring registers it, so there's no lookup at
 * run time. Events stay in this process and aren't stored: work that must happen goes into a queue
 * job or Kafka's outbox inside the transaction.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnEvent {

    /** When the method runs. */
    When when() default When.NOW;

    /**
     * Runs the method on a virtual thread instead of the emitter's, after {@code emit} returns (or
     * after the commit). A failure is logged, and the emitter never sees it.
     */
    boolean async() default false;

    /** Methods for one event run lowest first; equal ones by class and method name. */
    int order() default 0;

    /** When a listener runs. */
    enum When {
        /**
         * During {@code emit}, on the emitter's thread and in its transaction. What the method
         * throws goes to the emitter and rolls the transaction back, as a direct call would.
         */
        NOW,
        /**
         * Once the emitter's transaction commits, never if it rolls back; at once outside a
         * transaction. Use it for work that must not happen for rolled-back data, such as mail.
         */
        AFTER_COMMIT
    }
}
