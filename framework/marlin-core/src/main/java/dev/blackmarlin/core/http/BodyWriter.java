package dev.blackmarlin.core.http;

import java.io.IOException;
import java.io.OutputStream;

/** Writes a response body as it's sent, so a large body never sits in memory whole. */
@FunctionalInterface
public interface BodyWriter {

    /**
     * Writes the body. Don't close the stream; the engine does.
     *
     * @param out the connection's output
     * @throws IOException when writing fails, such as when the client goes away
     */
    void writeTo(OutputStream out) throws IOException;
}
