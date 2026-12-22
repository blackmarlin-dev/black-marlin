package dev.blackmarlin.kafka.chain;

import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.kafka.app.OrderPlaced;

/** Skips orders placed by test customers: the consumer method doesn't run for them. */
public class SkipTestOrders implements Interceptor {

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        if (invocation.payload().orElse(null) instanceof OrderPlaced order && order.customer().startsWith("test-")) {
            return null;
        }
        return invocation.proceed();
    }
}
