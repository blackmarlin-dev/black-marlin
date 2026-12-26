package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;

/**
 * Runs around a route handler, like a NestJS interceptor. Use it with
 * {@code @UseInterceptors({{Name}}Interceptor.class)} on a controller or route.
 */
@Injectable
public class {{Name}}Interceptor implements Interceptor {

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        // Before the handler.
        Object result = invocation.proceed();
        // After the handler: return result, or another value to send instead.
        return result;
    }
}
