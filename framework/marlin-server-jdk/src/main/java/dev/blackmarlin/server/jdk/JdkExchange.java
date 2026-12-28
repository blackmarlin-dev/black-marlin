package dev.blackmarlin.server.jdk;

import com.sun.net.httpserver.HttpExchange;
import dev.blackmarlin.core.spi.Exchange;
import dev.blackmarlin.core.spi.ResponseHeaders;
import java.io.FilterInputStream;
import java.io.IOException;
import dev.blackmarlin.core.http.BodyWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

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
    public List<String> headerNames() {
        return List.copyOf(exchange.getRequestHeaders().keySet());
    }

    @Override
    public byte[] body() throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return in.readAllBytes();
        }
    }

    @Override
    public InputStream bodyStream() {
        // The app may close the body before the answer goes out (try-with-resources around a read
        // that fails with 413). Closing the JDK stream drains 64 KB and stops there, so the drain
        // before a 413 couldn't run and the client would get a reset. The JDK closes the real stream
        // when the exchange ends.
        return new FilterInputStream(exchange.getRequestBody()) {
            private boolean closed;

            @Override
            public int read() throws IOException {
                open();
                return super.read();
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                open();
                return super.read(buffer, offset, length);
            }

            @Override
            public long skip(long n) throws IOException {
                open();
                return super.skip(n);
            }

            @Override
            public int available() throws IOException {
                open();
                return super.available();
            }

            @Override
            public void close() {
                closed = true;
            }

            private void open() throws IOException {
                if (closed) {
                    throw new IOException("The request body stream is closed");
                }
            }
        };
    }

    @Override
    public String remoteAddress() {
        var address = exchange.getRemoteAddress();
        return address == null ? "" : address.getAddress().getHostAddress();
    }

    @Override
    public void respond(int status, ResponseHeaders headers, byte[] body) throws IOException {
        if (status == 413) {
            swallowBody();
        }
        headers(headers);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    @Override
    public void respond(int status, ResponseHeaders headers, long length, BodyWriter body) throws IOException {
        if (status == 413) {
            swallowBody();
        }
        headers(headers);
        // The JDK server reads 0 as "chunked" and -1 as "no body".
        exchange.sendResponseHeaders(status, length < 0 ? 0 : length == 0 ? -1 : length);
        if (length != 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                body.writeTo(out);
            }
        }
    }

    private void headers(ResponseHeaders headers) {
        var out = exchange.getResponseHeaders();
        headers.forEach((name, value) -> out.put(name, List.of(value)));
        if (!headers.cookies().isEmpty()) {
            out.put("Set-Cookie", headers.cookies());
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
