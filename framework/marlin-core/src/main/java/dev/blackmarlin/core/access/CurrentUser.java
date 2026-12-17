package dev.blackmarlin.core.access;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.ParamResolver;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The signed-in caller as a route parameter:
 *
 * <pre>{@code
 * @Get("/me")
 * @Authenticated
 * public Profile me(@CurrentUser Principal user) { ... }
 * }</pre>
 *
 * <p>The route's access check runs first, so the parameter is never {@code null}. On a
 * {@code @Public} route nobody is signed in, and the build says so.
 */
@Documented
@dev.blackmarlin.annotations.ParamSource(CurrentUser.Resolver.class)
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface CurrentUser {

    /** Reads the {@link Principal} the route's access check stored on the request. */
    final class Resolver implements ParamResolver<Principal> {

        /** Created by the generated wiring. */
        public Resolver() {
        }

        @Override
        public Principal resolve(Context ctx) {
            return Principal.current(ctx).orElseThrow(() -> HttpStatusException.unauthorized(
                "Sign in first: this route reads @CurrentUser. Mark the route @Authenticated, @Roles or @Permission."));
        }
    }
}
