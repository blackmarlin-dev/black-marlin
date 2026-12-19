package dev.blackmarlin.grpc;

import dev.blackmarlin.server.helidon.HelidonProtocol;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.grpc.GrpcRouting;

/** The app's gRPC services, handed to the Helidon engine: on the app's port, or on {@code marlin.grpc.port}. */
final class GrpcProtocol implements HelidonProtocol {

    private final GrpcRouting.Builder routing;
    private final int port;
    private final String host;

    GrpcProtocol(GrpcRouting.Builder routing, int port, String host) {
        this.routing = routing;
        this.port = port;
        this.host = host;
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
        if (port < 0) {
            server.addRouting(routing);
        } else {
            server.putSocket("grpc", socket -> socket.host(host).port(port).addRouting(routing));
        }
    }
}
