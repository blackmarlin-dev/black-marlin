package dev.blackmarlin.grpc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Makes a stub for another gRPC service. Put it on a {@code @Provides} method that takes a
 * {@link GrpcChannel}; the generated wiring passes the channel configured in
 * {@code marlin.grpc.clients.<value>.*}:
 *
 * <pre>{@code
 * @Provides
 * @GrpcClient("billing")
 * static BillingGrpc.BillingBlockingStub billing(GrpcChannel channel) {
 *     return BillingGrpc.newBlockingStub(channel);
 * }
 * }</pre>
 *
 * <p>The build records the client and the service its stub calls, for {@code marlin services}.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface GrpcClient {

    /** The client's name, which its settings are under, such as {@code billing}. */
    String value();
}
