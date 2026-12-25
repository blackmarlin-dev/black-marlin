package dev.blackmarlin.grpc;

import dev.blackmarlin.core.spi.Exchange;
import java.util.List;
import java.util.Map;

/**
 * An rpc seen as a request, so the access check, authenticators and {@code Context.current()} work
 * as for routes: method {@code POST}, path {@code /<full method name>}, metadata as headers.
 * Nothing is sent through it; the call answers in gRPC.
 */
final class GrpcExchange implements Exchange {

    private final String method;
    private final Map<String, List<String>> metadata;
    private final String remote;

    GrpcExchange(String method, Map<String, List<String>> metadata, String remote) {
        this.method = method;
        this.metadata = metadata;
        this.remote = remote;
    }

    @Override
    public String method() {
        return "POST";
    }

    @Override
    public String rawPath() {
        return "/" + method;
    }

    @Override
    public String rawQuery() {
        return null;
    }

    @Override
    public List<String> header(String name) {
        return metadata.getOrDefault(name.toLowerCase(java.util.Locale.ROOT), List.of());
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
    public void respond(int status, dev.blackmarlin.core.spi.ResponseHeaders headers, byte[] body) {
        throw new UnsupportedOperationException("A gRPC call answers in gRPC, not with an HTTP response.");
    }
}
