package dev.blackmarlin.storage;

import java.net.URI;
import java.time.Instant;
import java.util.Map;

/**
 * Where a browser or another service sends a file directly, without passing it through the app.
 * Send it with {@code PUT}, the headers listed here, and the file as the body.
 *
 * @param url     the signed URL
 * @param method  always {@code PUT}
 * @param headers headers the request must carry, such as {@code Content-Type}
 * @param expires when the URL stops working
 */
public record PresignedUpload(URI url, String method, Map<String, String> headers, Instant expires) {
}
