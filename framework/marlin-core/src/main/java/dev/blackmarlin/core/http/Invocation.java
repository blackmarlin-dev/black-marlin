package dev.blackmarlin.core.http;

import java.util.concurrent.Callable;

/**
 * One call to a route, as an {@link Interceptor} sees it.
 */
public final class Invocation {

    private final Context context;
    private final Route route;
    private final Callable<Object> next;

    /**
     * Creates an invocation. Black Marlin creates these; tests of an interceptor can too.
     *
     * @param context the request
     * @param route   the matched route
     * @param next    runs the remaining interceptors and the handler, returning the JSON value
     */
    public Invocation(Context context, Route route, Callable<Object> next) {
        this.context = context;
        this.route = route;
        this.next = next;
    }

    public Context context() {
        return context;
    }

    public Route route() {
        return route;
    }

    /**
     * The handler, as declared: for example {@code com.acme.orders.OrdersController#create}.
     *
     * @return the route's source
     */
    public String handler() {
        return route.source();
    }

    /**
     * Runs the rest of the chain: later interceptors, then binding, validation and the handler.
     *
     * @return the value the handler sent as JSON, or {@code null} if it sent something else or
     *         nothing
     * @throws Exception whatever the handler or a later interceptor threw
     */
    public Object proceed() throws Exception {
        return next.call();
    }
}
