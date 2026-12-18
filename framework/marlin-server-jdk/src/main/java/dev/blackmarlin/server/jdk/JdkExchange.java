package dev.blackmarlin.server.jdk;

import com.sun.net.httpserver.HttpExchange;
import dev.blackmarlin.core.spi.Exchange;
import java.io.IOException;
import dev.blackmarlin.core.http.BodyWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;

final class JdkExchange implements Exchange {

    private final HttpExchange exchange;

    JdkExchange(HttpExchange exchange) {
        this.exchange = exchange;
    }

    @Override
    public String method() {
        return exchange.getRequestMethod();
    }

    @Override
    public String rawPath() {
        return exchange.getRequestURI().getRawPath();
    }

    @Override
    public String rawQuery() {
        return exchange.getRequestURI().getRawQuery();
    }

    @Override
    public List<String> header(String name) {
        List<String> values = exchange.getRequestHeaders().get(name);
        return values == null ? List.of() : values;
    }

    @Override
    public byte[] body() throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return in.readAllBytes();
        }
    }

    @Override
    public InputStream bodyStream() {
        return exchange.getRequestBody();
    }

    @Override
    public String remoteAddress() {
        var address = exchange.getRemoteAddress();
        return address == null ? "" : address.getAddress().getHostAddress();
    }

    @Override
    public void respond(int status, Map<String, List<String>> headers, byte[] body) throws IOException {
        headers.forEach((name, values) -> exchange.getResponseHeaders().put(name, List.copyOf(values)));
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    @Override
    public void respond(int status, Map<String, List<String>> headers, long length, BodyWriter body) throws IOException {
        headers.forEach((name, values) -> exchange.getResponseHeaders().put(name, List.copyOf(values)));
        // The JDK server reads 0 as "chunked" and -1 as "no body".
        exchange.sendResponseHeaders(status, length < 0 ? 0 : length == 0 ? -1 : length);
        if (length != 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                body.writeTo(out);
            }
        }
    }
}
