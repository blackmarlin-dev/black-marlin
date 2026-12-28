package dev.blackmarlin.events;

/**
 * A {@code NOW} or {@code AFTER_COMMIT} listener threw a checked exception. Unchecked ones come out
 * of {@link AppEvents#emit} as they were thrown, so their status mappings still apply.
 */
public final class ListenerException extends RuntimeException {

    ListenerException(String message, Throwable cause) {
        super(message, cause);
    }
}
