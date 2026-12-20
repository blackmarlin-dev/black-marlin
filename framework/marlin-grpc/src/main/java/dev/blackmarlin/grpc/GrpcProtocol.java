package dev.blackmarlin.grpc;

import dev.blackmarlin.server.helidon.HelidonProtocol;
import io.helidon.webserver.WebServerConfig;
import io.helidon.webserver.grpc.GrpcReflectionFeature;
import io.helidon.webserver.grpc.GrpcRouting;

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
        if (port < 0) {
            server.addRouting(routing);
        } else {
            server.putSocket("grpc", socket -> socket.host(host).port(port).addRouting(routing));
        }
        if (reflection) {
            server.addFeature(GrpcReflectionFeature.create(r -> r.enabled(true)));
        }
    }
}
