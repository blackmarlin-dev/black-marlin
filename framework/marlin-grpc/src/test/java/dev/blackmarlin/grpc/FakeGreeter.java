package dev.blackmarlin.grpc;

import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import io.grpc.stub.StreamObserver;

/** Another team's Greeter, as StubGrpc serves it for the client tests. */
public class FakeGreeter extends GreeterGrpc.GreeterImplBase {

    private final String who;

    public FakeGreeter(String who) {
        this.who = who;
    }

    @Override
    public void sayHello(HelloRequest request, StreamObserver<HelloReply> replies) {
        replies.onNext(HelloReply.newBuilder().setMessage(who + " says hello to " + request.getName()).build());
        replies.onCompleted();
    }

    @Override
    public void slow(HelloRequest request, StreamObserver<HelloReply> replies) {
        try {
            Thread.sleep(3_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        replies.onNext(HelloReply.newBuilder().setMessage("too late").build());
        replies.onCompleted();
    }
}
