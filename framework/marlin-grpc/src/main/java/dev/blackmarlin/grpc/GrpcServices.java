package dev.blackmarlin.grpc;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's {@link GrpcService} classes. Generated wiring adds them, one call per class:
 *
 * <pre>{@code
 * GrpcServices.of(c).service(GreeterGrpc.SERVICE_NAME, "com.example.Greeter",
 *     GrpcCalls.unary(GreeterGrpc.getSayHelloMethod(), app.access(AccessRule.authenticated()),
 *         (ctx, request, grpc) -> greeter.sayHello(request), "com.example.Greeter#sayHello"));
 * }</pre>
 */
public final class GrpcServices {

    /** One service: its full name, the class that serves it, and its rpcs. */
    public record Service(String name, String source, List<GrpcCalls.Call<?, ?>> calls) {
    }

    private final List<Service> services = new ArrayList<>();

    private GrpcServices() {
    }

    /** The app's services, created on first use. */
    public static GrpcServices of(Container container) {
        synchronized (container) {
            return container.find(GrpcServices.class).orElseGet(() -> {
                GrpcServices services = new GrpcServices();
                container.register(GrpcServices.class, services);
                return services;
            });
        }
    }

    public synchronized void service(String name, String source, GrpcCalls.Call<?, ?>... calls) {
        for (Service existing : services) {
            if (existing.name().equals(name)) {
                throw new IllegalStateException(source + " and " + existing.source() + " both serve " + name + ". Keep one"
                    + " @GrpcService class per service.");
            }
        }
        services.add(new Service(name, source, List.of(calls)));
    }

    public synchronized List<Service> list() {
        return List.copyOf(services);
    }
}
