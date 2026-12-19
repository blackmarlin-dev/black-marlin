package dev.blackmarlin.grpc;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Middleware;
import io.grpc.MethodDescriptor;

/**
 * The rpcs of a {@link GrpcService}, as generated wiring declares them: the method descriptor
 * protoc generated, the access check (null for {@code @Public}), the handler and where it is.
 */
public final class GrpcCalls {

    private GrpcCalls() {
    }

    /** What kind of rpc it is, from the descriptor. */
    public enum Kind {
        UNARY, SERVER_STREAMING, CLIENT_STREAMING, BIDI_STREAMING
    }

    /** One rpc. Exactly one of the handlers is set, the one for its kind. */
    public record Call<Q, R>(MethodDescriptor<Q, R> descriptor, Kind kind, Middleware access, Unary<Q, R> unary,
                             ServerStreaming<Q, R> serverStreaming, ClientStreaming<Q, R> clientStreaming,
                             BidiStreaming<Q, R> bidiStreaming, String source) {
    }

    @FunctionalInterface
    public interface Unary<Q, R> {
        R handle(Context ctx, Q request, GrpcContext grpc) throws Exception;
    }

    @FunctionalInterface
    public interface ServerStreaming<Q, R> {
        void handle(Context ctx, Q request, Replies<R> replies, GrpcContext grpc) throws Exception;
    }

    @FunctionalInterface
    public interface ClientStreaming<Q, R> {
        R handle(Context ctx, Requests<Q> requests, GrpcContext grpc) throws Exception;
    }

    @FunctionalInterface
    public interface BidiStreaming<Q, R> {
        void handle(Context ctx, Requests<Q> requests, Replies<R> replies, GrpcContext grpc) throws Exception;
    }

    public static <Q, R> Call<Q, R> unary(MethodDescriptor<Q, R> descriptor, Middleware access, Unary<Q, R> handler,
                                          String source) {
        return new Call<>(descriptor, Kind.UNARY, access, handler, null, null, null, source);
    }

    public static <Q, R> Call<Q, R> serverStreaming(MethodDescriptor<Q, R> descriptor, Middleware access,
                                                    ServerStreaming<Q, R> handler, String source) {
        return new Call<>(descriptor, Kind.SERVER_STREAMING, access, null, handler, null, null, source);
    }

    public static <Q, R> Call<Q, R> clientStreaming(MethodDescriptor<Q, R> descriptor, Middleware access,
                                                    ClientStreaming<Q, R> handler, String source) {
        return new Call<>(descriptor, Kind.CLIENT_STREAMING, access, null, null, handler, null, source);
    }

    public static <Q, R> Call<Q, R> bidiStreaming(MethodDescriptor<Q, R> descriptor, Middleware access,
                                                  BidiStreaming<Q, R> handler, String source) {
        return new Call<>(descriptor, Kind.BIDI_STREAMING, access, null, null, null, handler, source);
    }
}
