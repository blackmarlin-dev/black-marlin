package dev.blackmarlin.core.http;

/**
 * Supplies a route parameter for an annotation marked {@code @ParamSource}, such as
 * {@code @CurrentUser}. Throw {@link HttpStatusException} to end the request, for example with
 * 401 when nobody is signed in.
 *
 * @param <T> the type it provides
 */
@FunctionalInterface
public interface ParamResolver<T> {

    /**
     * @param ctx the current request
     * @return the parameter's value
     * @throws Exception to fail the request; HttpStatusException sets the status
     */
    T resolve(Context ctx) throws Exception;
}
