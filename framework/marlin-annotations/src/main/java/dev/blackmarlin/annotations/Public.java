package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Anyone may call this route, signed in or not. Routes are denied by default: every route, or its
 * controller, says who may call it with {@code @Public}, {@link Authenticated}, {@link Roles} or
 * {@link Permission}, and the build fails for a route that says nothing.
 *
 * <p>On a method it replaces the controller's rule, for example to open a sign-in route inside an
 * {@code @Authenticated} controller.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Public {
}
