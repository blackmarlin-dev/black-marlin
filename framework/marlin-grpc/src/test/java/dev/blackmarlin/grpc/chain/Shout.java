package dev.blackmarlin.grpc.chain;

import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.grpc.GrpcContext;
import dev.blackmarlin.grpc.app.proto.HelloReply;

/** Replaces a unary reply with a louder one when asked to, or with the wrong type when asked to. */
public class Shout implements Interceptor {

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        GrpcContext grpc = invocation.details(GrpcContext.class).orElseThrow();
        Object reply = invocation.proceed();
        if (grpc.header("x-wrong").isPresent()) {
            return "not a reply";
        }
        if (grpc.header("x-shout").isPresent() && reply instanceof HelloReply hello) {
            return hello.toBuilder().setMessage(hello.getMessage().toUpperCase(java.util.Locale.ROOT)).build();
        }
        return reply;
    }
}
