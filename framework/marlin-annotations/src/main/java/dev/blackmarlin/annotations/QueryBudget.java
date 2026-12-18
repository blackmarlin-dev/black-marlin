package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The most SQL statements a route may run. Going over fails the request in tests, logs a warning
 * in dev, and is logged in production (once a minute per route), naming any statement that ran
 * more than once: usually a query in a loop.
 *
 * <pre>{@code
 * @Get("/{id}")
 * @QueryBudget(3)
 * public OrderDetails findOne(@Param UUID id) { ... }
 * }</pre>
 *
 * <p>On a controller it applies to each route without its own {@code @QueryBudget}. It counts
 * the statements of the handler and its interceptors; set {@code marlin.query-budget.on-exceeded}
 * to {@code fail}, {@code warn} or {@code log} to choose what happens in a profile.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface QueryBudget {

    /** The most statements the route may run. At least 1. */
    int value();
}
