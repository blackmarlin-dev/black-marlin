package dev.blackmarlin.queue;

/**
 * Thrown by a worker when running the job again can't succeed, such as an email to an address
 * that doesn't exist. The job fails at once, without its remaining attempts, and stays in the
 * failed list, where it can still be retried by hand. Your own exceptions can say the same with
 * {@code @NotRetryable}.
 *
 * <pre>{@code
 * @Worker("invoices")
 * public void send(Invoice invoice) {
 *     Customer customer = customers.find(invoice.customerId())
 *         .orElseThrow(() -> new PermanentFailure("Customer " + invoice.customerId() + " was deleted."));
 *     ...
 * }
 * }</pre>
 */
public class PermanentFailure extends RuntimeException {

    public PermanentFailure(String message) {
        super(message);
    }

    public PermanentFailure(String message, Throwable cause) {
        super(message, cause);
    }
}
