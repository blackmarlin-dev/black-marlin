package dev.blackmarlin.core.spi;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** One HTTP request/response as an engine sees it. Engines implement this; applications don't. */
public interface Exchange {

    String method();

    /** Raw, still-encoded path, without the query string. */
    String rawPath();

    /** Raw query string without '?', or {@code null}. */
    String rawQuery();

    /** Values of a request header, matched case-insensitively. Empty when absent. */
    List<String> header(String name);

    byte[] body() throws IOException;

    String remoteAddress();

    /**
     * Sends the response. Called exactly once per exchange. A header with several values, such as
     * {@code Set-Cookie}, is sent as that many header lines.
     */
    void respond(int status, Map<String, List<String>> headers, byte[] body) throws IOException;
}
