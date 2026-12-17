package dev.blackmarlin.security;

import dev.blackmarlin.annotations.ParamSource;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The signed-in caller, as set by {@link JwtGuard}:
 *
 * <pre>{@code
 * @Get("/me")
 * @UseGuards(JwtGuard.class)
 * public Profile me(@CurrentUser Principal user) { ... }
 * }</pre>
 *
 * <p>Without a signed-in caller the request fails with 401, so the parameter is never
 * {@code null}. Put the route behind {@code @UseGuards(JwtGuard.class)}.
 */
@Documented
@ParamSource(CurrentUser.Resolver.class)
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface CurrentUser {

    /** Reads the {@link Principal} that {@link JwtGuard} stored on the request. */
    final class Resolver implements dev.blackmarlin.core.http.ParamResolver<Principal> {

        /** Created by the generated wiring. */
        public Resolver() {
        }

        @Override
        public Principal resolve(dev.blackmarlin.core.http.Context ctx) {
            return Principal.current(ctx).orElseThrow(() -> dev.blackmarlin.core.http.HttpStatusException.unauthorized(
                "Sign in first: this route reads @CurrentUser, so put it behind @UseGuards(JwtGuard.class) and send a bearer token."));
        }
    }
}
