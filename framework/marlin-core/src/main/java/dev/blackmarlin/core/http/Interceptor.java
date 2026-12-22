package dev.blackmarlin.core.http;

/**
 * Runs around a route handler, like a NestJS interceptor: after middleware and guards, around
 * parameter binding, validation and the handler itself. Unlike middleware, it sees the value the
 * handler returned before it's written as JSON, and can replace it.
 *
 * <pre>{@code
 * @Injectable
 * public class TimingInterceptor implements Interceptor {
 *     public Object intercept(Invocation invocation) throws Exception {
 *         long start = System.nanoTime();
 *         try {
 *             return invocation.proceed();
 *         } finally {
 *             invocation.context().header("Server-Timing", "app;dur=" + (System.nanoTime() - start) / 1e6);
 *         }
 *     }
 * }
 * }</pre>
 *
 * <p>Apply one with {@code @UseInterceptors(TimingInterceptor.class)} on a controller or route
 * method, or to every application route with {@code app.useInterceptor(...)}. Global interceptors
 * run first, then the controller's, then the method's.
 *
 * <p>The same interceptor can run around gRPC calls: {@code @UseInterceptors} on a
 * {@code @GrpcService} class or rpc method, or {@code app.useInterceptor(timing, HTTP, GRPC)}.
 * {@link Invocation#type()} says which kind of call it's in; for a unary rpc, {@code proceed()}
 * returns the reply, and returning another reply of the same message type replaces it.
 *
 * <p>What {@link #intercept} returns decides the response body:
 * <ul>
 *   <li>the value from {@link Invocation#proceed()}: the response is left as the handler wrote it</li>
 *   <li>a different value: it's written as JSON instead, keeping the status</li>
 *   <li>without calling {@code proceed()}, a value is written as JSON, and {@code null} leaves
 *       whatever the interceptor wrote to the context (or 204 if nothing)</li>
 * </ul>
 * Exceptions from {@code proceed()} pass through, so an interceptor can catch and translate them.
 */
@FunctionalInterface
public interface Interceptor {

    /**
     * Handles one call to a route.
     *
     * @param invocation the request, the route and a way to run the rest of the chain
     * @return the response value; see the class description
     * @throws Exception passed on to Black Marlin's error handling
     */
    Object intercept(Invocation invocation) throws Exception;
}
