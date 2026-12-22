package dev.blackmarlin.grpc;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.core.http.HttpMethod;
import io.grpc.ServerServiceDefinition;
import io.grpc.health.v1.HealthProto;
import io.grpc.protobuf.ProtoFileDescriptorSupplier;
import io.helidon.webserver.grpc.GrpcRouting;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Serves the app's {@link GrpcService} classes through the Helidon engine, on the app's port or
 * on {@code marlin.grpc.port}, with the standard health service, reflection in dev
 * ({@code marlin.grpc.reflection}), and messages up to {@code marlin.grpc.max-message-size} (4MB).
 * An app without gRPC services is left alone.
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
        long max = app.config().getSize("marlin.grpc.max-message-size", 4L * 1024 * 1024);
        if (max <= 0 || max > Integer.MAX_VALUE) {
            throw new dev.blackmarlin.core.config.ConfigException("marlin.grpc.max-message-size is " + max + " bytes. Use a size"
                + " from 1 byte to 2GB, such as 4MB.");
        }
        GrpcRouting.Builder routing = GrpcRouting.builder();
        int rpcs = 0;
        Set<String> names = new LinkedHashSet<>();
        for (GrpcServices.Service service : services) {
            // From the generated descriptor, which carries the .proto schema reflection answers with.
            ServerServiceDefinition.Builder definition = ServerServiceDefinition.builder(service.descriptor());
            for (GrpcCalls.Call<?, ?> call : service.calls()) {
                add(definition, app, call, expose, (int) max);
                rpcs++;
            }
            ServerServiceDefinition built = definition.build();
            // With its .proto file, so reflection can answer with the schema.
            if (service.descriptor().getSchemaDescriptor() instanceof ProtoFileDescriptorSupplier schema) {
                routing.service(schema.getFileDescriptor(), () -> built);
            } else {
                routing.service(built);
            }
            names.add(service.name());
        }
        routing.service(HealthProto.getDescriptor(), new GrpcHealth(app, Set.copyOf(names), Duration.ofSeconds(5)));
        int port = app.config().getInt("marlin.grpc.port", -1);
        String host = app.config().getString("marlin.server.host", "0.0.0.0");
        boolean dev = app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"));
        boolean reflection = app.config().getBoolean("marlin.grpc.reflection", dev);
        app.protocol(new GrpcProtocol(routing, port, host, reflection));
        if (dev) {
            devUi(app, services);
        }
        LOG.log(System.Logger.Level.DEBUG, "gRPC: " + services.size() + " service(s), " + rpcs + " rpc(s), "
            + (port < 0 ? "on the app's port" : "on port " + port) + (reflection ? ", with reflection" : ""));
    }

    /** The Dev UI lists the rpcs next to the routes. */
    private static void devUi(MarlinApp app, List<GrpcServices.Service> services) {
        app.internalRoute(HttpMethod.GET, "/_marlin/api/grpc", ctx -> {
            List<Map<String, Object>> rpcs = new java.util.ArrayList<>();
            for (GrpcServices.Service service : services) {
                for (GrpcCalls.Call<?, ?> call : service.calls()) {
                    Map<String, Object> rpc = new LinkedHashMap<>();
                    rpc.put("method", call.descriptor().getFullMethodName());
                    rpc.put("kind", call.kind().name());
                    rpc.put("source", call.source());
                    rpc.put("public", call.access() == null);
                    rpc.put("guards", call.guards().stream().map(g -> name(g.getClass())).toList());
                    rpc.put("interceptors", call.chain(app.interceptors(dev.blackmarlin.core.http.Invocation.Type.GRPC)).stream()
                        .map(i -> name(i.getClass())).toList());
                    rpcs.add(rpc);
                }
            }
            int port = app.config().getInt("marlin.grpc.port", -1);
            ctx.json(Map.of("rpcs", rpcs, "port", port < 0 ? "the app's port" : String.valueOf(port)));
        }, "marlin-grpc#dev");
    }

    /** A class's name for the Dev UI; a lambda by the class it's written in. */
    static String name(Class<?> type) {
        String name = type.getName();
        int lambda = name.indexOf("$$Lambda");
        return lambda < 0 ? name : name.substring(0, lambda) + " (lambda)";
    }

    private static <Q, R> void add(ServerServiceDefinition.Builder definition, MarlinApp app, GrpcCalls.Call<Q, R> call,
                                   boolean expose, int maxMessageSize) {
        definition.addMethod(call.descriptor(), new CallHandler<>(app, call, expose, maxMessageSize));
    }
}
