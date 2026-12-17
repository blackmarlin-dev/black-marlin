package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Signed-in callers with these roles may call this route; others get 401 or 403.
 *
 * <pre>{@code
 * @Roles("ADMIN")                                    // ADMIN
 * @Roles({"ADMIN", "SUPPORT"})                       // ADMIN or SUPPORT
 * @Roles(value = {"ADMIN", "AUDITOR"}, match = ALL)  // ADMIN and AUDITOR
 * }</pre>
 *
 * <p>With {@link Permission} on the same route, the caller needs both. On a method it replaces the
 * controller's rule.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Roles {

    /** The roles, such as {@code "ADMIN"}. */
    String[] value();

    /** {@link Match#ANY} (the default) needs one of the roles; {@link Match#ALL} needs every one. */
    Match match() default Match.ANY;
}
