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

    /**
     * How much of a refused body is read and dropped before answering 413. The JDK server drains
     * only 64 KB before closing, so a client still sending gets a reset instead of the answer.
     * Tomcat swallows 2 MB the same way; past that, the connection closes.
     */
    private static final long SWALLOW = 2L * 1024 * 1024;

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
        if (status == 413) {
            swallowBody();
        }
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
        if (status == 413) {
            swallowBody();
        }
        headers.forEach((name, values) -> exchange.getResponseHeaders().put(name, List.copyOf(values)));
        // The JDK server reads 0 as "chunked" and -1 as "no body".
        exchange.sendResponseHeaders(status, length < 0 ? 0 : length == 0 ? -1 : length);
        if (length != 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                body.writeTo(out);
            }
        }
    }

    private void swallowBody() {
        try {
            InputStream in = exchange.getRequestBody();
            byte[] buffer = new byte[16 * 1024];
            long left = SWALLOW;
            int n;
            while (left > 0 && (n = in.read(buffer, 0, (int) Math.min(buffer.length, left))) > 0) {
                left -= n;
            }
        } catch (IOException e) {
            // The client went away or the body ended badly: the answer may still get through.
        }
    }
}
