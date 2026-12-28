package dev.blackmarlin.core.spi;

import dev.blackmarlin.core.http.BodyWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/** One HTTP request/response as an engine sees it. Engines implement this; applications don't. */
public interface Exchange {

    String method();

    /** Raw, still-encoded path, without the query string. */
    String rawPath();

    /** Raw query string without '?', or {@code null}. */
    String rawQuery();

    /** Values of a request header, matched case-insensitively. Empty when absent. */
    List<String> header(String name);

    /**
     * The names of the request's headers, each once, for passing them all on as a gateway does.
     * Engines override this; the default knows none.
     */
    default List<String> headerNames() {
        return List.of();
    }

    /** The whole request body. Marlin reads it through {@link #bodyStream()}. */
    byte[] body() throws IOException;

    /**
     * The request body as a stream, read at most once. Engines override this so large bodies,
     * such as uploads, aren't held in memory; the default reads {@link #body()}.
     */
    default InputStream bodyStream() throws IOException {
        return new ByteArrayInputStream(body());
    }

    String remoteAddress();

    /**
     * Sends the response. Called exactly once per exchange. Each of {@link ResponseHeaders#cookies()}
     * is sent as its own {@code Set-Cookie} line.
     */
    void respond(int status, ResponseHeaders headers, byte[] body) throws IOException;

    /**
     * Sends a response whose body is written as it goes, such as a file download. Called instead
     * of {@link #respond(int, ResponseHeaders, byte[])}, exactly once. Engines override this to stream; the
     * default collects the body first.
     *
     * @param length the body's size in bytes, or {@code -1} when unknown (sent chunked)
     */
    default void respond(int status, ResponseHeaders headers, long length, BodyWriter body) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        body.writeTo(out);
        respond(status, headers, out.toByteArray());
    }
}
