package dev.blackmarlin.server.helidon;

import dev.blackmarlin.core.spi.Exchange;
import dev.blackmarlin.core.spi.ResponseHeaders;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.webserver.http.ServerRequest;
import io.helidon.webserver.http.ServerResponse;
import java.io.IOException;
import dev.blackmarlin.core.http.BodyWriter;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;

final class HelidonExchange implements Exchange {

    private final ServerRequest request;
    private final ServerResponse response;

    HelidonExchange(ServerRequest request, ServerResponse response) {
        this.request = request;
        this.response = response;
    }

    @Override
    public String method() {
        return request.prologue().method().text();
    }

    @Override
    public String rawPath() {
        return request.prologue().uriPath().rawPath();
    }

    @Override
    public String rawQuery() {
        String raw = request.prologue().query().rawValue();
        return raw == null || raw.isEmpty() ? null : raw;
    }

    @Override
    public List<String> header(String name) {
        return request.headers().all(HeaderNames.create(name), List::of);
    }

    @Override
    public List<String> headerNames() {
        List<String> names = new java.util.ArrayList<>();
        request.headers().forEach(header -> names.add(header.name()));
        return names;
    }

    @Override
    public byte[] body() throws IOException {
        try (InputStream in = bodyStream()) {
            return in.readAllBytes();
        }
    }

    @Override
    public InputStream bodyStream() {
        return request.content().hasEntity() ? request.content().inputStream() : InputStream.nullInputStream();
    }

    @Override
    public String remoteAddress() {
        return request.remotePeer().address() instanceof InetSocketAddress inet && inet.getAddress() != null
            ? inet.getAddress().getHostAddress()
            : "";
    }

    @Override
    public void respond(int status, ResponseHeaders headers, byte[] body) {
        response.status(Status.create(status));
        headers(headers);
        response.send(body);
    }

    @Override
    public void respond(int status, ResponseHeaders headers, long length, BodyWriter body) throws IOException {
        response.status(Status.create(status));
        headers(headers);
        if (length >= 0) {
            response.contentLength(length);
        }
        try (OutputStream out = response.outputStream()) {
            body.writeTo(out);
        }
    }

    private void headers(ResponseHeaders headers) {
        headers.forEach((name, value) -> response.header(HeaderNames.create(name), value));
        List<String> cookies = headers.cookies();
        if (!cookies.isEmpty()) {
            response.header(HeaderNames.SET_COOKIE, cookies.toArray(String[]::new));
        }
    }
}
