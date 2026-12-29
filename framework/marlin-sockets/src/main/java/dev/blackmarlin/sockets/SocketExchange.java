package dev.blackmarlin.sockets;

import dev.blackmarlin.core.spi.Exchange;
import dev.blackmarlin.core.spi.ResponseHeaders;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The request that opened a connection, seen as a request so the access check, authenticators,
 * guards and {@code Context.current()} work as for routes: when the client connects, and again
 * around each message. Nothing is sent through it; a socket answers in frames.
 */
final class SocketExchange implements Exchange {

    private final String path;
    private final String query;
    private final Map<String, List<String>> headers;
    private final String remote;

    /**
     * @param headers by lower-case name
     */
    SocketExchange(String path, String query, Map<String, List<String>> headers, String remote) {
        this.path = path;
        this.query = query;
        this.headers = Map.copyOf(headers);
        this.remote = remote;
    }

    @Override
    public String method() {
        return "GET";
    }

    @Override
    public String rawPath() {
        return path;
    }

    @Override
    public String rawQuery() {
        return query;
    }

    @Override
    public List<String> header(String name) {
        return headers.getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
    }

    @Override
    public List<String> headerNames() {
        return List.copyOf(headers.keySet());
    }

    @Override
    public byte[] body() {
        return new byte[0];
    }

    @Override
    public String remoteAddress() {
        return remote;
    }

    @Override
    public void respond(int status, ResponseHeaders headers, byte[] body) {
        throw new UnsupportedOperationException("A socket answers in frames, not with an HTTP response.");
    }
}
