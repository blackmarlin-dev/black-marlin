package dev.blackmarlin.grpc.errors;

import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.grpc.GrpcService;
import dev.blackmarlin.grpc.Replies;
import dev.blackmarlin.grpc.Requests;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.grpc.app.proto.Summary;

/** Throws the app's own exceptions from rpcs (ADR 0051). */
@GrpcService(GreeterGrpc.class)
@Public
public class FailingGreeter {

    public HelloReply sayHello(HelloRequest request) {
        throw new OrderNotFound(request.getName());
    }

    public void listGreetings(HelloRequest request, Replies<HelloReply> replies) {
    }

    public Summary record(Requests<HelloRequest> requests) {
        return Summary.getDefaultInstance();
    }

    public void chat(Requests<HelloRequest> requests, Replies<HelloReply> replies) {
    }

    public HelloReply secret(HelloRequest request) {
        throw new PaymentDeclined(30);
    }

    public HelloReply mine(HelloRequest request) {
        return HelloReply.getDefaultInstance();
    }

    public HelloReply fail(HelloRequest request) {
        throw new IllegalStateException("not mapped");
    }

    public HelloReply slow(HelloRequest request) {
        return HelloReply.getDefaultInstance();
    }
}
