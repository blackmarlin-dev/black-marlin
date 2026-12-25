package dev.blackmarlin.tests.allocation;

import dev.blackmarlin.core.spi.Exchange;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One request, sent many times; the last answer's status is kept. */
final class Request implements Exchange {

    private final String method;
    private final String path;
    private final String query;
    private final byte[] body;
    int status;

    Request(String method, String path, String query, byte[] body) {
        this.method = method;
        this.path = path;
        this.query = query;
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
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "content-type", "accept" -> List.of("application/json");
            default -> List.of();
        };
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
    }
}
