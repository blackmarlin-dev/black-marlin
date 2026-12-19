package dev.blackmarlin.grpc.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Permission;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.ValidationException;
import dev.blackmarlin.core.validation.Violation;
import dev.blackmarlin.grpc.GrpcContext;
import dev.blackmarlin.grpc.GrpcException;
import dev.blackmarlin.grpc.GrpcService;
import dev.blackmarlin.grpc.Replies;
import dev.blackmarlin.grpc.Requests;
import dev.blackmarlin.grpc.app.proto.GreeterGrpc;
import dev.blackmarlin.grpc.app.proto.HelloReply;
import dev.blackmarlin.grpc.app.proto.HelloRequest;
import dev.blackmarlin.grpc.app.proto.Summary;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.List;

@GrpcService(GreeterGrpc.class)
@Public
public class Greeter {

    private final Greetings greetings;

    public Greeter(Greetings greetings) {
        this.greetings = greetings;
    }

    public HelloReply sayHello(HelloRequest request, GrpcContext context) {
        String from = context.caller().map(c -> " (signed in as " + c.subject() + ")").orElse("");
        return reply(greetings.greet(request.getName()) + from);
    }

    public void listGreetings(HelloRequest request, Replies<HelloReply> replies) {
        for (int i = 1; i <= request.getCount(); i++) {
            replies.send(reply(greetings.greet(request.getName()) + " #" + i));
        }
    }

    public Summary record(Requests<HelloRequest> requests) {
        List<String> names = new ArrayList<>();
        for (HelloRequest request : requests) {
            names.add(request.getName());
        }
        return Summary.newBuilder().setCount(names.size()).setNames(String.join(",", names)).build();
    }

    public void chat(Requests<HelloRequest> requests, Replies<HelloReply> replies) {
        for (HelloRequest request : requests) {
            replies.send(reply(greetings.greet(request.getName())));
        }
    }

    @Roles("ADMIN")
    public HelloReply secret(HelloRequest request) {
        return reply("the secret");
    }

    @Authenticated
    @Permission(rule = OwnName.class)
    public HelloReply mine(HelloRequest request) {
        return reply("yours, " + request.getName());
    }

    public HelloReply fail(HelloRequest request) {
        switch (request.getName()) {
            case "missing" -> throw new HttpStatusException(404, "No greeting for missing.");
            case "invalid" -> throw new ValidationException(List.of(new Violation("name", "must not be 'invalid'")));
            case "exists" -> throw new GrpcException(Status.Code.ALREADY_EXISTS, "That greeting exists.");
            default -> throw new IllegalStateException("boom");
        }
    }

    public HelloReply slow(HelloRequest request) {
        try {
            Thread.sleep(10_000);
        } catch (InterruptedException e) {
            greetings.interrupted.countDown();
            Thread.currentThread().interrupt();
        }
        return reply("too late");
    }

    private static HelloReply reply(String message) {
        return HelloReply.newBuilder().setMessage(message).build();
    }
}
