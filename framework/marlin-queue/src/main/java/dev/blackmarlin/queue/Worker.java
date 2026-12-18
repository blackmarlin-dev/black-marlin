package dev.blackmarlin.queue;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs the jobs of a queue. Put it on a public method of a provider; the method takes the job's
 * payload, and optionally the {@link QueueJob}:
 *
 * <pre>{@code
 * @Worker("emails")
 * public void send(WelcomeEmail email) { ... }
 *
 * @Worker(value = "invoices", concurrency = 4)
 * public void render(InvoiceRequest request, QueueJob job) { ... }
 * }</pre>
 *
 * <p>Throwing fails the attempt: the job runs again after its backoff, until it has no attempts
 * left. A queue has one worker method. The build checks the method; the generated wiring
 * registers it, and {@link Queues} runs it once the app has started.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Worker {

    /** The queue's name: letters, digits, '.', '_' and '-'. */
    String value();

    /**
     * How many jobs of this queue an instance runs at once, each on its own virtual thread.
     * {@code marlin.queues.<name>.concurrency} overrides it; 0 runs none here.
     */
    int concurrency() default 1;
}
