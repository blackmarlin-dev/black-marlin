package dev.blackmarlin.core.http;

/**
 * Allows or denies a request before its handler runs, like a NestJS guard. A guard that returns
 * {@code false} produces 403 Forbidden; throw {@link HttpStatusException} with 401 for a missing
 * or invalid identity.
 */
@FunctionalInterface
public interface Guard {

    boolean canActivate(Context ctx) throws Exception;

    /** This guard as middleware, which is how routes run it. */
    default Middleware asMiddleware() {
        return (ctx, next) -> {
            if (!canActivate(ctx)) {
                throw new HttpStatusException(403, "Access denied by " + getClass().getSimpleName());
            }
            next.run();
        };
    }
}
