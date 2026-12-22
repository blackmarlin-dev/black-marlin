package dev.blackmarlin.core.errors;

/**
 * Builds the answer for an exception and its subclasses, when a status from
 * {@code @ErrorStatus} isn't enough. Make it a provider of a module; the build reads {@code E}
 * from the declaration and registers it for the whole app.
 *
 * <pre>{@code
 * public final class PaymentErrors implements ErrorMapper<PaymentDeclined> {
 *     public ErrorAnswer map(PaymentDeclined e) {
 *         return ErrorAnswer.status(402).title("Payment declined").with("retryAfter", e.retryAfter());
 *     }
 * }
 * }</pre>
 *
 * <p>The mapper for the most specific class of the exception wins; for one class, a mapper wins
 * over {@code @ErrorStatus}.
 *
 * @param <E> the exception it answers for
 */
@FunctionalInterface
public interface ErrorMapper<E extends Throwable> {

    /**
     * The answer for one exception.
     *
     * @param error the exception
     * @return the answer: a status from 400 to 599, and optionally a title, detail and more members
     */
    ErrorAnswer map(E error);
}
