package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Any signed-in caller may call this route; others get 401. Callers are recognised by the app's
 * {@code Authenticator} providers, such as {@code JwtAuthenticator} from marlin-security.
 *
 * <p>On a controller it covers every route; a route's own {@link Public}, {@link Roles} or
 * {@link Permission} replaces it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Authenticated {
}
