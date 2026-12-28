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
    Map<String, List<String>> allHeaders;
    byte[] responseBody;

    FakeExchange(String method, String path, Map<String, String> requestHeaders, String body) {
        this(method, path, requestHeaders, body.getBytes(StandardCharsets.UTF_8));
    }

    FakeExchange(String method, String path, Map<String, String> requestHeaders, byte[] body) {
        this.method = method;
        this.path = path;
        this.requestHeaders = requestHeaders;
        this.body = body;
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
    public List<String> headerNames() {
        return List.copyOf(requestHeaders.keySet());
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
    public void respond(int status, dev.blackmarlin.core.spi.ResponseHeaders headers, byte[] body) {
        this.status = status;
        this.allHeaders = Map.copyOf(headers.toMap());
        Map<String, String> first = new java.util.LinkedHashMap<>();
        this.allHeaders.forEach((name, values) -> first.put(name, values.getFirst()));
        this.headers = Map.copyOf(first);
        this.responseBody = body;
    }
}
