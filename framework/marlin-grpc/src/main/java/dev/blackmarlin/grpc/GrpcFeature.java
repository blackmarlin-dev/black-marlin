package dev.blackmarlin.grpc;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.Feature;
import io.grpc.ServerServiceDefinition;
import io.helidon.webserver.grpc.GrpcRouting;
import java.util.List;

/**
 * Serves the app's {@link GrpcService} classes through the Helidon engine, on the app's port or
 * on {@code marlin.grpc.port}. An app without gRPC services is left alone.
 */
public final class GrpcFeature implements Feature {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.grpc");

    @Override
    public String name() {
        return "grpc";
    }

    @Override
    public void install(MarlinApp app) {
        List<GrpcServices.Service> services = app.container().find(GrpcServices.class).map(GrpcServices::list).orElse(List.of());
        if (services.isEmpty()) {
            return;
        }
        boolean expose = app.config().hasProfile("dev") || app.config().hasProfile("test");
        GrpcRouting.Builder routing = GrpcRouting.builder();
        int rpcs = 0;
        for (GrpcServices.Service service : services) {
            ServerServiceDefinition.Builder definition = ServerServiceDefinition.builder(service.name());
            for (GrpcCalls.Call<?, ?> call : service.calls()) {
                add(definition, app, call, expose);
                rpcs++;
            }
            routing.service(definition.build());
        }
        int port = app.config().getInt("marlin.grpc.port", -1);
        String host = app.config().getString("marlin.server.host", "0.0.0.0");
        app.protocol(new GrpcProtocol(routing, port, host));
        LOG.log(System.Logger.Level.DEBUG, "gRPC: " + services.size() + " service(s), " + rpcs + " rpc(s), "
            + (port < 0 ? "on the app's port" : "on port " + port));
    }

    private static <Q, R> void add(ServerServiceDefinition.Builder definition, MarlinApp app, GrpcCalls.Call<Q, R> call,
                                   boolean expose) {
        definition.addMethod(call.descriptor(), new CallHandler<>(app, call, expose));
    }
}
