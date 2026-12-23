package dev.blackmarlin.locks;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a provider's method on one instance at a time: the one holding the lock named
 * {@link #value()}. Put it on a public method that takes nothing:
 *
 * <pre>{@code
 * @Leader("inventory:warehouse-feed")
 * public void readWarehouseFeed() throws InterruptedException {
 *     while (!Thread.currentThread().isInterrupted()) {
 *         feed.next().forEach(stock::apply);
 *     }
 * }
 * }</pre>
 *
 * <ul>
 *   <li>Each instance tries to take the lock; the one that does runs the method, on its own
 *       virtual thread, while the lock is renewed.</li>
 *   <li>The method is interrupted when the lock is lost (its lease ran out or the store said
 *       another instance has it) and when the app stops. Leave the work when interrupted.</li>
 *   <li>When the method returns or throws, the lock is released and any instance may take it
 *       again. A method meant to run for ever loops.</li>
 *   <li>Leaders are off in the {@code test} profile unless {@code marlin.leaders.enabled} is true;
 *       tests call the method directly.</li>
 * </ul>
 *
 * <p>The app needs {@link Locks}: {@code marlin add locks}. The build checks the method; the
 * generated wiring registers it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Leader {

    /** The lock's name, unique in the app, such as {@code inventory:warehouse-feed}: 1 to 200 characters. */
    String value();

    /**
     * How long the lock lasts without renewal, such as {@code 30s}, {@code 500ms} or {@code 2m}.
     * It's renewed at a third of that; after a crash, another instance takes over within about
     * this long.
     */
    String lease() default "30s";
}
