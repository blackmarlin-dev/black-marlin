package dev.blackmarlin.mongo;

import java.time.Duration;
import org.bson.Document;

/** An index declared by a generated document mapper. */
public record IndexSpec(Document keys, String name, boolean unique, String partial, Duration expiry) {
}
