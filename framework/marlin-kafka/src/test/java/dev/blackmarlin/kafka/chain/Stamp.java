package dev.blackmarlin.kafka.chain;

import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.kafka.EventContext;
import dev.blackmarlin.kafka.app.TestScope;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Notes each event it runs around, with the tenant it runs for. */
public class Stamp implements Interceptor {

    public final List<String> stamped = new CopyOnWriteArrayList<>();
    private final TestScope scope;

    public Stamp(TestScope scope) {
        this.scope = scope;
    }

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        EventContext event = invocation.details(EventContext.class).orElseThrow();
        stamped.add(event.topic() + " for " + scope.dataScope());
        return invocation.proceed();
    }
}
