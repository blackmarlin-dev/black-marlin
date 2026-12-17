package dev.blackmarlin.core.json;

/** Thrown when JSON can't be read or written. Request-body errors become 400 responses. */
public class JsonException extends RuntimeException {

    public JsonException(String message) {
        super(message);
    }

    public JsonException(String message, Throwable cause) {
        super(message, cause);
    }
}
