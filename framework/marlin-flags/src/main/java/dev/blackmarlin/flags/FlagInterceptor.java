package dev.blackmarlin.flags;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import java.util.function.Supplier;

/**
 * What {@link Flag} adds to a route: 404 while the flag is off for the caller. Generated wiring
 * creates it; the app's {@link Flags} is found as it starts.
 */
public final class FlagInterceptor implements Interceptor {

    private final String name;
    private final Supplier<Flags> flags;

    /** For generated wiring. */
    public FlagInterceptor(MarlinApp app, String name) {
        this.name = name;
        FlagRoutes routes = FlagRoutes.of(app.container());
        routes.add(name);
        this.flags = routes::flags;
    }

    public FlagInterceptor(Flags flags, String name) {
        this.name = name;
        this.flags = () -> flags;
    }

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        if (!flags.get().on(name)) {
            throw HttpStatusException.notFound("Not found");
        }
        return invocation.proceed();
    }
}
