package dev.blackmarlin.core.http;

import dev.blackmarlin.core.spi.Exchange;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** An in-memory request for pipeline tests; records the response it gets. */
final class FakeExchange implements Exchange {

    private final String method;
    private final String path;
    private final Map<String, String> requestHeaders;
    private final byte[] body;
    int status;
    Map<String, String> headers;
    byte[] responseBody;

    FakeExchange(String method, String path, Map<String, String> requestHeaders, String body) {
        this.method = method;
        this.path = path;
        this.requestHeaders = requestHeaders;
        this.body = body.getBytes(StandardCharsets.UTF_8);
    }

    String bodyText() {
        return new String(responseBody, StandardCharsets.UTF_8);
    }

    @Override
    public String method() {
        return method;
    }

    @Override
    public String rawPath() {
        return path;
    }

    @Override
    public String rawQuery() {
        return null;
    }

    @Override
    public List<String> header(String name) {
        for (Map.Entry<String, String> e : requestHeaders.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                return List.of(e.getValue());
            }
        }
        return List.of();
    }

    @Override
    public byte[] body() {
        return body;
    }

    @Override
    public String remoteAddress() {
        return "127.0.0.1";
    }

    @Override
    public void respond(int status, Map<String, String> headers, byte[] body) {
        this.status = status;
        this.headers = Map.copyOf(headers);
        this.responseBody = body;
    }
}
