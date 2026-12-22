package dev.blackmarlin.core.http;

import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * One call into the app, as an {@link Interceptor} sees it: an HTTP request to a route, a gRPC
 * call, or an event a consumer handles. {@link #type()} says which.
 */
public final class Invocation {

    /** The kinds of call an interceptor can run around. */
    public enum Type {
        /** A request to a route. */
        HTTP,
        /** A call to a {@code @GrpcService} method. */
        GRPC,
        /** An event handed to a {@code @Consumer} method. */
        EVENT
    }

    private final Type type;
    private final Context context;
    private final Route route;
    private final String handler;
    private final Object details;
    private final Object payload;
    private final Callable<Object> next;

    /**
     * Creates an HTTP invocation. Black Marlin creates these; tests of an interceptor can too.
     *
     * @param context the request
     * @param route   the matched route
     * @param next    runs the remaining interceptors and the handler, returning the JSON value
     */
    public Invocation(Context context, Route route, Callable<Object> next) {
        this(Type.HTTP, context, route, route.source(), null, null, next);
    }

    private Invocation(Type type, Context context, Route route, String handler, Object details, Object payload,
                       Callable<Object> next) {
        this.type = type;
        this.context = context;
        this.route = route;
        this.handler = handler;
        this.details = details;
        this.payload = payload;
        this.next = next;
    }

    /**
     * Creates a gRPC or event invocation. marlin-grpc and marlin-kafka create these; tests of an
     * interceptor can too.
     *
     * @param type    {@link Type#GRPC} or {@link Type#EVENT}
     * @param context the request a gRPC call runs as; null for an event
     * @param handler the method that handles it, such as {@code com.acme.OrderGrpcService#placeOrder}
     * @param details the kind's details: marlin-grpc's {@code GrpcContext}, marlin-kafka's
     *                {@code EventContext}
     * @param next    runs the remaining interceptors and the handler
     * @return the invocation
     */
    public static Invocation of(Type type, Context context, String handler, Object details, Callable<Object> next) {
        return of(type, context, handler, details, null, next);
    }

    /**
     * Creates a gRPC or event invocation with what the handler is given.
     *
     * @param type    {@link Type#GRPC} or {@link Type#EVENT}
     * @param context the request a gRPC call runs as; null for an event
     * @param handler the method that handles it, such as {@code com.acme.OrderGrpcService#placeOrder}
     * @param details the kind's details: marlin-grpc's {@code GrpcContext}, marlin-kafka's
     *                {@code EventContext}
     * @param payload the event, or a gRPC call's request message; null when there's no single one
     * @param next    runs the remaining interceptors and the handler
     * @return the invocation
     */
    public static Invocation of(Type type, Context context, String handler, Object details, Object payload,
                                Callable<Object> next) {
        if (type == Type.HTTP) {
            throw new IllegalArgumentException("An HTTP invocation needs its route. Use new Invocation(context, route, next).");
        }
        return new Invocation(type, context, null, handler, details, payload, next);
    }

    /**
     * Which kind of call this is. Check it before reading what only one kind has, such as
     * {@link #route()}.
     *
     * @return HTTP, GRPC or EVENT
     */
    public Type type() {
        return type;
    }

    /**
     * The request: the HTTP request, or the request a gRPC call runs as.
     *
     * @return the context
     * @throws IllegalStateException for an event, which has no request; read
     *         {@code details(EventContext.class)} instead
     */
    public Context context() {
        if (context == null) {
            throw new IllegalStateException("invocation.context() is for HTTP and gRPC calls, but " + handler + " is handling an "
                + type + ", which has no request. Read invocation.details(EventContext.class) for the event's topic, key and"
                + " headers, or check invocation.type() first.");
        }
        return context;
    }

    /**
     * The matched route, for HTTP calls.
     *
     * @return the route
     * @throws IllegalStateException for a gRPC call or an event, which have no route
     */
    public Route route() {
        if (route == null) {
            throw new IllegalStateException("invocation.route() is for HTTP routes, but " + handler + " is handling a " + type
                + " call. Check invocation.type() before reading the route, or apply this interceptor to HTTP only.");
        }
        return route;
    }

    /**
     * The details of a gRPC call or an event: {@code invocation.details(GrpcContext.class)} for the
     * method, metadata and deadline, {@code invocation.details(EventContext.class)} for the topic,
     * partition, offset, key and headers.
     *
     * @param kind the details' class
     * @param <T>  the details' type
     * @return the details, or empty for HTTP or when they're of another class
     */
    public <T> Optional<T> details(Class<T> kind) {
        return kind.isInstance(details) ? Optional.of(kind.cast(details)) : Optional.empty();
    }

    /**
     * What the handler is given: the event a consumer handles, or the request message of a gRPC
     * call that takes one. An interceptor can skip an event by its content, returning without
     * calling {@link #proceed()}.
     *
     * @return the event or request message; empty for HTTP (read the request through
     *         {@link #context()}) and for a gRPC call that streams its requests
     */
    public Optional<Object> payload() {
        return Optional.ofNullable(payload);
    }

    /**
     * The handler, as declared: for example {@code com.acme.orders.OrdersController#create},
     * {@code com.acme.orders.OrderGrpcService#placeOrder} or {@code com.acme.billing.BillingConsumer#on}.
     *
     * @return the handler's class and method
     */
    public String handler() {
        return handler;
    }

    /**
     * Runs the rest of the chain: later interceptors, then the handler.
     *
     * @return for HTTP, the value the handler sent as JSON, or {@code null} if it sent something
     *         else or nothing; for a unary or client-streaming gRPC call, the reply; for a
     *         streaming reply or an event, {@code null}
     * @throws Exception whatever the handler or a later interceptor threw
     */
    public Object proceed() throws Exception {
        return next.call();
    }
}
