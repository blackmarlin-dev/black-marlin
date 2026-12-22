package dev.blackmarlin.grpc.chain;

import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.RateLimit;
import dev.blackmarlin.annotations.UseGuards;
import dev.blackmarlin.annotations.UseInterceptors;
import dev.blackmarlin.grpc.GrpcService;
import dev.blackmarlin.grpc.Replies;
import dev.blackmarlin.grpc.Requests;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.grpc.app.proto.Summary;

/** The Greeter service with a guard, an interceptor on every rpc and a rate limit (ADR 0050). */
@GrpcService(GreeterGrpc.class)
@Public
@UseInterceptors(Shout.class)
public class GuardedGreeter {

    @UseGuards(OpenHours.class)
    public HelloReply sayHello(HelloRequest request) {
        return reply("Hello " + request.getName());
    }

    public void listGreetings(HelloRequest request, Replies<HelloReply> replies) {
        for (int i = 1; i <= request.getCount(); i++) {
            replies.send(reply("Hello " + request.getName() + " #" + i));
        }
    }

    public Summary record(Requests<HelloRequest> requests) {
        int count = 0;
        for (HelloRequest ignored : requests) {
            count++;
        }
        return Summary.newBuilder().setCount(count).build();
    }

    public void chat(Requests<HelloRequest> requests, Replies<HelloReply> replies) {
        for (HelloRequest request : requests) {
            replies.send(reply(request.getName()));
        }
    }

    @RateLimit(requests = 2, per = "PT1M", by = RateLimit.By.ROUTE)
    public HelloReply secret(HelloRequest request) {
        return reply("the secret");
    }

    public HelloReply mine(HelloRequest request) {
        return reply("yours");
    }

    public HelloReply fail(HelloRequest request) {
        throw new IllegalStateException("boom");
    }

    public HelloReply slow(HelloRequest request) {
        return reply("slow");
    }

    private static HelloReply reply(String message) {
        return HelloReply.newBuilder().setMessage(message).build();
    }
}
