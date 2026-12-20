package {{pkg}};

import {{javaPkg}}.{{Service}}Grpc;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.grpc.GrpcChannel;
import dev.blackmarlin.grpc.GrpcClient;

/**
 * Calls the {{Service}} gRPC service from {{proto}}, at marlin.grpc.clients.{{key}} in
 * application.yml. Inject {{Service}}Grpc.{{Service}}BlockingStub where you call it. A call
 * gives up after marlin.grpc.clients.{{key}}.deadline (10s), or sooner when the rpc the app is
 * handling has less time left. Failures are StatusRuntimeException, with the service's status.
 */
@Module(exports = {{Service}}Grpc.{{Service}}BlockingStub.class)
public final class {{Name}}GrpcClientModule {

    @Provides
    @GrpcClient("{{key}}")
    static {{Service}}Grpc.{{Service}}BlockingStub {{method}}(GrpcChannel channel) {
        return {{Service}}Grpc.newBlockingStub(channel);
    }
}
