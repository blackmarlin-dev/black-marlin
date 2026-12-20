package dev.blackmarlin.grpc.client;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.grpc.GrpcChannel;
import dev.blackmarlin.grpc.GrpcClient;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;

@Module(controllers = Relay.class)
public final class ClientModule {

    @Provides
    @GrpcClient("upstream")
    static GreeterGrpc.GreeterBlockingStub upstream(GrpcChannel channel) {
        return GreeterGrpc.newBlockingStub(channel);
    }
}
