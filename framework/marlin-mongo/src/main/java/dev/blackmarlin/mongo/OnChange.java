package dev.blackmarlin.mongo;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a method for each change to a {@link Document} collection, from a MongoDB change stream. Put
 * it on a public method of a provider that takes a {@link DocumentChange} of the record:
 *
 * <pre>{@code
 * @OnChange
 * public void audit(DocumentChange<Order> change) { ... }
 *
 * @OnChange(value = DocumentChange.Operation.INSERT, name = "welcome-emails")
 * public void welcome(DocumentChange<Customer> change) { ... }
 * }</pre>
 *
 * <p>The listener resumes where it stopped after a restart: its position is saved in
 * {@code marlin_change_streams} after the method returns, so a change can arrive more than once and
 * methods must be safe to repeat. One instance of the app runs each listener at a time. Throwing
 * retries the change, after a backoff, up to {@link #attempts()}; then it's logged and the next
 * runs. Change streams need a replica set, as transactions do.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnChange {

    /** The changes to run for. */
    DocumentChange.Operation[] value() default {
        DocumentChange.Operation.INSERT, DocumentChange.Operation.UPDATE,
        DocumentChange.Operation.REPLACE, DocumentChange.Operation.DELETE};

    /**
     * The name its position is saved under. Empty means {@code Class#method}; set one before
     * renaming the method, or it starts again from now.
     */
    String name() default "";

    /** Tries per change before it's logged and skipped. */
    int attempts() default 3;
}
