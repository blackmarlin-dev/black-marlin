package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Signed-in callers with these permissions, or who pass these rules, may call this route; others
 * get 401 or 403. Ask for the exact permission the route needs, such as {@code "orders:refund"}.
 *
 * <pre>{@code
 * @Permission("orders:refund")
 * @Permission({"orders:read", "orders:export"})                         // either one
 * @Permission(value = {"orders:read", "orders:export"}, match = ALL)    // both
 * @Permission(rule = OwnsOrder.class)                                   // a typed rule
 * @Permission(value = "orders:read-any", rule = OwnsOrder.class, match = ANY)
 * }</pre>
 *
 * <p>A rule is a class implementing {@code dev.blackmarlin.core.access.Rule<T>}. The processor
 * passes it the route parameter of type {@code T}, or the one {@link #param()} names, and fails
 * the build when there is no such parameter. Rules run after the parameters are bound.
 *
 * <p>Mixing names and rules needs an explicit {@code match}: "this permission or the ownership
 * rule" opens the route to everyone with the permission, so say which you mean.
 *
 * <p>With {@link Roles} on the same route, the caller needs both. On a method it replaces the
 * controller's rule.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Permission {

    /** The permissions, such as {@code "orders:read"}. */
    String[] value() default {};

    /** Rule classes implementing {@code Rule<T>}, each given a route parameter. */
    Class<?>[] rule() default {};

    /** The Java name of the parameter the rules read, when more than one has their type. */
    String param() default "";

    /** {@link Match#ANY} (the default) needs one of them; {@link Match#ALL} needs every one. */
    Match match() default Match.ANY;
}
