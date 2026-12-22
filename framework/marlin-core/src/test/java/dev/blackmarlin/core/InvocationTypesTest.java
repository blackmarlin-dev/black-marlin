package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.IdempotencyInterceptor;
import dev.blackmarlin.core.http.InMemoryIdempotencyStore;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.core.http.Route;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Invocations of the kinds beyond HTTP, and global interceptors by kind (ADR 0050). */
class InvocationTypesTest {

    /** Details a gRPC call might carry; core never names marlin-grpc's own class. */
    record Details(String method) {
    }

    @Test
    void anInvocationBeyondHttpHasNoRouteButSaysWhatItIs() throws Exception {
        Invocation invocation = Invocation.of(Invocation.Type.GRPC, null, "shop.OrderGrpcService#place",
            new Details("shop.Orders/Place"), () -> "reply");
        assertEquals(Invocation.Type.GRPC, invocation.type());
        assertEquals("shop.OrderGrpcService#place", invocation.handler());
        assertEquals("shop.Orders/Place", invocation.details(Details.class).orElseThrow().method());
        assertTrue(invocation.details(String.class).isEmpty());
        assertEquals("reply", invocation.proceed());
        IllegalStateException e = assertThrows(IllegalStateException.class, invocation::route);
        assertEquals("invocation.route() is for HTTP routes, but shop.OrderGrpcService#place is handling a GRPC call. Check"
            + " invocation.type() before reading the route, or apply this interceptor to HTTP only.", e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Invocation.of(Invocation.Type.HTTP, null, "x", null, () -> null));
    }

    @Test
    void anEventHasNoRequestButCarriesThePayload() throws Exception {
        Invocation invocation = Invocation.of(Invocation.Type.EVENT, null, "Billing#on", new Details("orders.placed"),
            "the event", () -> null);
        assertEquals("the event", invocation.payload().orElseThrow());
        IllegalStateException e = assertThrows(IllegalStateException.class, invocation::context);
        assertEquals("invocation.context() is for HTTP and gRPC calls, but Billing#on is handling an EVENT, which has no"
            + " request. Read invocation.details(EventContext.class) for the event's topic, key and headers, or check"
            + " invocation.type() first.", e.getMessage());
        assertTrue(Invocation.of(Invocation.Type.GRPC, null, "x", null, () -> null).payload().isEmpty());
    }

    @Test
    void anHttpInvocationKeepsItsRoute() {
        Route route = new Route(HttpMethod.GET, "/orders", List.of(), ctx -> { }, "shop.OrdersController#list", false);
        Invocation invocation = new Invocation(null, route, () -> null);
        assertEquals(Invocation.Type.HTTP, invocation.type());
        assertSame(route, invocation.route());
        assertEquals("shop.OrdersController#list", invocation.handler());
        assertTrue(invocation.details(Object.class).isEmpty());
        assertTrue(invocation.payload().isEmpty());
    }

    @Test
    void idempotencyRefusesToRunBeyondHttp() {
        IdempotencyInterceptor idempotency = new IdempotencyInterceptor(InMemoryIdempotencyStore::new, false, Duration.ofHours(1));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> idempotency.intercept(
            Invocation.of(Invocation.Type.GRPC, null, "shop.OrderGrpcService#place", null, () -> null)));
        assertTrue(e.getMessage().startsWith("IdempotencyInterceptor is for HTTP routes, but it's applied to"
            + " shop.OrderGrpcService#place, a GRPC call. Apply it to HTTP only"), e.getMessage());
    }

    @Test
    void globalInterceptorsAreForRoutesUnlessKindsAreNamed() {
        MarlinApp app = new MarlinApp(Config.load(new String[0]));
        Interceptor plain = Invocation::proceed;
        Interceptor everywhere = Invocation::proceed;
        Interceptor events = Invocation::proceed;
        app.useInterceptor(plain);
        app.useInterceptor(everywhere, Invocation.Type.HTTP, Invocation.Type.GRPC, Invocation.Type.EVENT);
        app.useInterceptor(events, Invocation.Type.EVENT, Invocation.Type.EVENT);
        assertEquals(List.of(plain, everywhere), app.interceptors(Invocation.Type.HTTP));
        assertEquals(List.of(everywhere), app.interceptors(Invocation.Type.GRPC));
        assertEquals(List.of(everywhere, events), app.interceptors(Invocation.Type.EVENT));
    }
}
