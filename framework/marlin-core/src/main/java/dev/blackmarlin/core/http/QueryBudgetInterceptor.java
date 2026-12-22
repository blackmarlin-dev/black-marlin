package dev.blackmarlin.core.http;

import dev.blackmarlin.core.query.QueryLog;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What {@code @QueryBudget} adds to a route or an rpc: after the handler, compares the statements
 * it ran with the budget. Over it, {@code marlin.query-budget.on-exceeded} decides: {@code fail}
 * answers 500 ({@code INTERNAL} for an rpc) with the reason (the default in the {@code test}
 * profile), {@code warn} logs every time (the
 * default in {@code dev}), and {@code log} logs at most once a minute per route (the default
 * elsewhere).
 */
public final class QueryBudgetInterceptor implements Interceptor {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.queries");
    private static final long QUIET_NANOS = 60_000_000_000L;

    /** What happens when a route goes over its budget. */
    public enum OnExceeded { FAIL, WARN, LOG }

    private final int budget;
    private final String route;
    private final Map<String, Long> lastLogged = new ConcurrentHashMap<>();

    /**
     * Creates the interceptor; generated wiring does this for each {@code @QueryBudget} route.
     *
     * @param budget the most statements allowed, at least 1
     * @param route  the route, such as {@code GET /orders/{id}}, or the rpc, such as
     *               {@code shop.Orders/Place}, for messages
     */
    public QueryBudgetInterceptor(int budget, String route) {
        if (budget < 1) {
            throw new IllegalArgumentException("@QueryBudget must be at least 1, not " + budget);
        }
        this.budget = budget;
        this.route = route;
    }

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        QueryLog log = QueryLog.current().orElse(null);
        int before = log == null ? 0 : log.count();
        Object result = invocation.proceed();
        if (log == null || log.count() - before <= budget) {
            return result;
        }
        if (invocation.context().attribute(dev.blackmarlin.core.metrics.Metrics.ATTRIBUTE)
            instanceof dev.blackmarlin.core.metrics.Metrics metrics) {
            metrics.counter("db.query.budget.exceeded", "Requests that ran more SQL statements than their @QueryBudget",
                "route", route).increment();
        }
        String message = message(log.count() - before, log);
        switch (onExceeded(invocation.context())) {
            case FAIL -> throw new HttpStatusException(500, message);
            case WARN -> LOG.log(System.Logger.Level.WARNING, message);
            case LOG -> {
                long now = System.nanoTime();
                Long last = lastLogged.get(route);
                if (last == null || now - last > QUIET_NANOS) {
                    lastLogged.put(route, now);
                    LOG.log(System.Logger.Level.WARNING, message);
                }
            }
        }
        return result;
    }

    static OnExceeded onExceeded(Context ctx) {
        String configured = ctx.config().get("marlin.query-budget.on-exceeded").orElse("");
        return switch (configured.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "fail" -> OnExceeded.FAIL;
            case "warn" -> OnExceeded.WARN;
            case "log" -> OnExceeded.LOG;
            default -> ctx.config().hasProfile("test") ? OnExceeded.FAIL
                : ctx.config().hasProfile("dev") ? OnExceeded.WARN : OnExceeded.LOG;
        };
    }

    private String message(int ran, QueryLog log) {
        StringBuilder s = new StringBuilder(route + " ran " + ran + " SQL statements, over its @QueryBudget(" + budget + ").");
        Map<String, Integer> repeated = log.repeated();
        // Twice is common without a loop (two relations to one table); three times rarely is.
        if (!repeated.isEmpty() && repeated.values().iterator().next() >= 3) {
            var top = repeated.entrySet().iterator().next();
            s.append(" This one ran ").append(top.getValue()).append(" times: ").append(top.getKey())
                .append(". A query per row is usually a loop: load the rows together, with a result shape or `= any(?)`.");
        } else {
            s.append(" Load less per request, or raise the budget if the work needs it.");
        }
        return s.toString();
    }
}
