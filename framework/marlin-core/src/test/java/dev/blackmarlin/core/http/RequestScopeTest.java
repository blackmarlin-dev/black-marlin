package dev.blackmarlin.core.http;

import static dev.blackmarlin.core.async.Async.async;
import static dev.blackmarlin.core.async.Async.await;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Proxy;
import org.junit.jupiter.api.Test;

class RequestScopeTest {

    private static Context fakeContext() {
        return (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] {Context.class},
            (proxy, method, args) -> method.getName().equals("toString") ? "fake" : null);
    }

    @Test
    void asyncTasksSeeTheCurrentRequest() throws Exception {
        Context ctx = fakeContext();
        Context seen = ScopedValue.where(RequestScope.CURRENT, ctx).call(() -> await(async(RequestScope::current)));
        assertSame(ctx, seen);
    }

    @Test
    void withoutARequestThereIsNothingToCarry() {
        assertFalse(await(async(() -> RequestScope.find().isPresent())));
    }
}
