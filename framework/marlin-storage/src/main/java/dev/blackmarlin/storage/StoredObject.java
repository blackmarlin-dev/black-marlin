package dev.blackmarlin.storage;

import java.time.Instant;

/**
 * A file in storage.
 *
 * @param key          its key, such as {@code avatars/2026/12/7f3c.png}
 * @param size         bytes
 * @param contentType  the type it was stored with
 * @param etag         an identifier for this version of its content, quoted
 * @param lastModified when it was last written
 */
public record StoredObject(String key, long size, String contentType, String etag, Instant lastModified) {
}
