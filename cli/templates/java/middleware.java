package {{pkg}};

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Middleware;
import dev.blackmarlin.core.http.Next;

/** Register it in Main: {@code .use(new {{Name}}Middleware())}, or for a path: {@code .use("/api", ...)}. */
public class {{Name}}Middleware implements Middleware {

    @Override
    public void handle(Context ctx, Next next) throws Exception {
        next.run();
    }
}
