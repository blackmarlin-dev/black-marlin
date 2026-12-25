package dev.blackmarlin.bench.jmh;

import dev.blackmarlin.core.spi.Exchange;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One request, sent as many times as JMH likes; the last response's status and size are kept. */
final class BenchExchange implements Exchange {

    private final String method;
    private final String path;
    private final String query;
    private final Map<String, List<String>> headers;
    private final byte[] body;
    int status;
    int length;

    BenchExchange(String method, String path, String query, Map<String, List<String>> headers, byte[] body) {
        this.method = method;
        this.path = path;
        this.query = query;
        this.headers = headers;
        this.body = body;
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
        return query;
    }

    @Override
    public List<String> header(String name) {
        return headers.getOrDefault(name.toLowerCase(Locale.ROOT), List.of());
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
        this.length = body.length;
    }
}
