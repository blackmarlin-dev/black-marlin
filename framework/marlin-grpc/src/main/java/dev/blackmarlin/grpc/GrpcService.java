package dev.blackmarlin.grpc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Serves a gRPC service from a {@code .proto} file. {@code value} is the class protoc's grpc-java
 * plugin generates for the service, such as {@code GreeterGrpc}. Each rpc is a public method named
 * after it in lower camel case, which the build checks against the generated descriptors:
 *
 * <pre>{@code
 * @GrpcService(GreeterGrpc.class)
 * @Authenticated
 * public class Greeter {
 *     public HelloReply sayHello(HelloRequest request) { ... }                        // unary
 *     public void listGreetings(HelloRequest request, Replies<HelloReply> replies) { ... }  // server streaming
 *     public Summary record(Requests<Point> points) { ... }                            // client streaming
 *     public void chat(Requests<Note> in, Replies<Note> out) { ... }                   // both ways
 * }
 * }</pre>
 *
 * <p>A {@link GrpcContext} may come last. List the class in its module's {@code controllers}.
 * Access is denied by default, as for routes: put {@code @Public}, {@code @Authenticated},
 * {@code @Roles} or {@code @Permission} on the class or the method.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface GrpcService {

    /** The class protoc generated for the service, such as {@code GreeterGrpc}. */
    Class<?> value();
}
