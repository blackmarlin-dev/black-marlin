package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Signed-in callers with these permissions may call this route; others get 401 or 403. Ask for
 * the exact permission the route needs, such as {@code "orders:refund"}.
 *
 * <pre>{@code
 * @Permission("orders:refund")
 * @Permission({"orders:read", "orders:export"})                 // either one
 * @Permission(value = {"orders:read", "orders:export"}, match = ALL)
 * }</pre>
 *
 * <p>With {@link Roles} on the same route, the caller needs both. On a method it replaces the
 * controller's rule.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Permission {

    /** The permissions, such as {@code "orders:read"}. */
    String[] value();

    /** {@link Match#ANY} (the default) needs one of them; {@link Match#ALL} needs every one. */
    Match match() default Match.ANY;
}
