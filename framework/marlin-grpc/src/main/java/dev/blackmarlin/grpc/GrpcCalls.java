package dev.blackmarlin.grpc;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Middleware;
import io.grpc.MethodDescriptor;
import java.util.List;

/**
 * The rpcs of a {@link GrpcService}, as generated wiring declares them: the method descriptor
 * protoc generated, the access check (null for {@code @Public}), the handler and where it is, and
 * the guards and interceptors from {@code @UseGuards}, {@code @UseInterceptors},
 * {@code @RateLimit} and {@code @QueryBudget}.
 */
public final class GrpcCalls {

    private GrpcCalls() {
    }

    /** What kind of rpc it is, from the descriptor. */
    public enum Kind {
        UNARY, SERVER_STREAMING, CLIENT_STREAMING, BIDI_STREAMING
    }

    /**
     * One rpc. Exactly one of the handlers is set, the one for its kind. Guards run after the
     * access check, in order; then the interceptors, around the handler.
     */
    public record Call<Q, R>(MethodDescriptor<Q, R> descriptor, Kind kind, Middleware access, Unary<Q, R> unary,
                             ServerStreaming<Q, R> serverStreaming, ClientStreaming<Q, R> clientStreaming,
                             BidiStreaming<Q, R> bidiStreaming, String source, List<Guard> guards,
                             List<Interceptor> interceptors) {

        public Call {
            guards = guards == null ? List.of() : List.copyOf(guards);
            interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
        }

        /** This rpc with these guards, the class's then the method's. */
        public Call<Q, R> withGuards(List<Guard> guards) {
            return new Call<>(descriptor, kind, access, unary, serverStreaming, clientStreaming, bidiStreaming, source, guards,
                interceptors);
        }

        /**
         * The interceptors around this rpc, outermost first: its rate limit, so refused calls do
         * no work; then the app's gRPC interceptors; then its query budget and the class's and
         * the method's interceptors, as for routes.
         */
        public List<Interceptor> chain(List<Interceptor> global) {
            if (global.isEmpty()) {
                return interceptors;
            }
            List<Interceptor> chain = new java.util.ArrayList<>(global.size() + interceptors.size());
            interceptors.stream().filter(dev.blackmarlin.core.http.RateLimitInterceptor.class::isInstance).forEach(chain::add);
            chain.addAll(global);
            interceptors.stream().filter(i -> !(i instanceof dev.blackmarlin.core.http.RateLimitInterceptor)).forEach(chain::add);
            return chain;
        }

        /** This rpc with these interceptors, outermost first. */
        public Call<Q, R> withInterceptors(List<Interceptor> interceptors) {
            return new Call<>(descriptor, kind, access, unary, serverStreaming, clientStreaming, bidiStreaming, source, guards,
                interceptors);
        }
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
        return new Call<>(descriptor, Kind.UNARY, access, handler, null, null, null, source, List.of(), List.of());
    }

    public static <Q, R> Call<Q, R> serverStreaming(MethodDescriptor<Q, R> descriptor, Middleware access,
                                                    ServerStreaming<Q, R> handler, String source) {
        return new Call<>(descriptor, Kind.SERVER_STREAMING, access, null, handler, null, null, source, List.of(), List.of());
    }

    public static <Q, R> Call<Q, R> clientStreaming(MethodDescriptor<Q, R> descriptor, Middleware access,
                                                    ClientStreaming<Q, R> handler, String source) {
        return new Call<>(descriptor, Kind.CLIENT_STREAMING, access, null, null, handler, null, source, List.of(), List.of());
    }

    public static <Q, R> Call<Q, R> bidiStreaming(MethodDescriptor<Q, R> descriptor, Middleware access,
                                                  BidiStreaming<Q, R> handler, String source) {
        return new Call<>(descriptor, Kind.BIDI_STREAMING, access, null, null, null, handler, source, List.of(), List.of());
    }
}
