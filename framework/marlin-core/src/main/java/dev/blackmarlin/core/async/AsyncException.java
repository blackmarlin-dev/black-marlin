package dev.blackmarlin.core.async;

/**
 * A promise failed with a checked exception, or waiting for it was interrupted. Unchecked
 * exceptions from a task are rethrown by {@link Async#await} as they are, so an
 * {@code HttpStatusException} thrown inside {@code async(...)} still sets the response status.
 */
public class AsyncException extends RuntimeException {

    /**
     * @param message what failed
     * @param cause   the original exception
     */
    public AsyncException(String message, Throwable cause) {
        super(message, cause);
    }
}
