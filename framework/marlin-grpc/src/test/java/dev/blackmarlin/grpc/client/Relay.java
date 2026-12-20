package dev.blackmarlin.grpc.client;

import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.grpc.GrpcService;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.grpc.client.proto.RelayGrpc;

/** Forwards to the upstream Greeter, so its calls happen while the app handles one. */
@Public
@GrpcService(RelayGrpc.class)
public class Relay {

    private final GreeterGrpc.GreeterBlockingStub upstream;

    public Relay(GreeterGrpc.GreeterBlockingStub upstream) {
        this.upstream = upstream;
    }

    public HelloReply forward(HelloRequest request) {
        HelloReply reply = request.getCount() > 0 ? upstream.slow(request) : upstream.sayHello(request);
        return HelloReply.newBuilder().setMessage("relayed: " + reply.getMessage()).build();
    }
}
