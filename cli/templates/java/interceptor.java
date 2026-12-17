package {{pkg}};

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.http.Next;

/**
 * Runs around request handling, like a NestJS interceptor. Register it in Main:
 * {@code .use(new {{Name}}Interceptor())}.
 */
public class {{Name}}Interceptor implements Middleware {

    @Override
    public void handle(Context ctx, Next next) throws Exception {
        // Before the handler.
        next.run();
        // After the handler.
    }
}
