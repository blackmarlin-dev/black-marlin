package dev.blackmarlin.mongo;

import java.time.Duration;
import org.bson.Document;

/**
 * An index declared by a generated document mapper.
 *
 * @param message for a unique index, the 409's detail when a value is taken, or empty for the
 *                default wording
 */
public record IndexSpec(Document keys, String name, boolean unique, String partial, Duration expiry, String message) {

    public IndexSpec(Document keys, String name, boolean unique, String partial, Duration expiry) {
        this(keys, name, unique, partial, expiry, "");
    }
}
