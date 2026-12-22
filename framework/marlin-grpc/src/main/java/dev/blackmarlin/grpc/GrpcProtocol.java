package dev.blackmarlin.grpc;

import dev.blackmarlin.server.helidon.HelidonProtocol;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.grpc.GrpcReflectionFeature;
import io.helidon.webserver.grpc.GrpcConfig;
import io.helidon.webserver.grpc.GrpcRouting;
import io.helidon.webserver.http2.Http2Config;

/**
 * The app's gRPC services, handed to the Helidon engine: on the app's port, or on
 * {@code marlin.grpc.port}, with reflection when it's on.
 */
final class GrpcProtocol implements HelidonProtocol {

    private final GrpcRouting.Builder routing;
    private final int port;
    private final String host;
    private final boolean reflection;

    GrpcProtocol(GrpcRouting.Builder routing, int port, String host, boolean reflection) {
        this.routing = routing;
        this.port = port;
        this.host = host;
        this.reflection = reflection;
    }

    @Override
    public String name() {
        return "gRPC";
    }

    @Override
    public String needs() {
        return "gRPC runs on the Helidon engine, which marlin-grpc brings: remove marlin.server.engine: jdk from the"
            + " configuration.";
    }

    @Override
    public void configure(WebServerConfig.Builder server) {
        // The engine turns off Helidon's protocol discovery (ADR 0044), so HTTP/2 is added here.
        if (port < 0) {
            server.addProtocol(Http2Config.create());
            server.addProtocol(GrpcConfig.create());
            server.addRouting(routing);
        } else {
            // HTTP/2 alone, so Helidon takes each connection at once instead of waiting, without a
            // time limit, for its first bytes to tell HTTP/1 from HTTP/2.
            server.putSocket("grpc", socket -> socket.host(host).port(port)
                .protocolsDiscoverServices(false)
                .addProtocol(Http2Config.create())
                .addProtocol(GrpcConfig.create())
                .addRouting(routing));
        }
        if (reflection) {
            server.addFeature(GrpcReflectionFeature.create(r -> r.enabled(true)));
        }
    }
}
