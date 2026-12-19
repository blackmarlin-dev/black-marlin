package dev.blackmarlin.kafka.app;

import dev.blackmarlin.core.spi.DataScope;
import java.util.concurrent.Callable;

/** A data scope like marlin-data's Tenants: "tenant:<id>" while work runs for a tenant. */
public class TestScope implements DataScope {

    private static final ScopedValue<String> CURRENT = ScopedValue.newInstance();

    @Override
    public String dataScope() {
        return CURRENT.isBound() ? CURRENT.get() : null;
    }

    @Override
    public <T> T runIn(String scope, Callable<T> work) throws Exception {
        return scope == null ? work.call() : ScopedValue.where(CURRENT, scope).call(work::call);
    }
}
