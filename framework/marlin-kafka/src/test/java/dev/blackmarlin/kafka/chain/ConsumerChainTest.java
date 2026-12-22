package dev.blackmarlin.kafka.chain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.kafka.EventContext;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.TestEvents;
import dev.blackmarlin.kafka.app.OrderPlaced;
import dev.blackmarlin.kafka.app.Shipment;
import dev.blackmarlin.kafka.app.TestScope;
import dev.blackmarlin.testing.TestApp;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Interceptors around consumer methods, and global interceptors for events (ADR 0050). */
class ConsumerChainTest {

    @Test
    void interceptorsRunAroundConsumersInsideTheirTenant() throws Exception {
        TestEvents events = new TestEvents();
        List<String> seen = new CopyOnWriteArrayList<>();
        AtomicInteger httpOnly = new AtomicInteger();
        MarlinApp marlin = Marlin.create(ChainModule.class, a -> a.container().override(Events.class, events),
            "--profile=test", "--marlin.test.kafka.enabled=false", "--marlin.dev.enabled=true");
        marlin.useInterceptor(invocation -> {
            String context;
            try {
                context = String.valueOf(invocation.context());
            } catch (IllegalStateException e) {
                context = e.getMessage();
            }
            seen.add(invocation.type() + " " + invocation.handler() + " "
                + invocation.details(EventContext.class).map(EventContext::topic).orElse("-") + " | " + context);
            return invocation.proceed();
        }, Invocation.Type.EVENT);
        marlin.useInterceptor(invocation -> {
            httpOnly.incrementAndGet();
            return invocation.proceed();
        });
        try (TestApp app = TestApp.start(marlin)) {
            app.get(TestScope.class).runIn("tenant:acme", () -> {
                Events publisher = app.get(Events.class);
                publisher.publish(new OrderPlaced(UUID.randomUUID(), "ada", 10));
                publisher.publish(new OrderPlaced(UUID.randomUUID(), "test-bot", 10));
                publisher.publish(new Shipment.Sent("P-1", "DHL"));
                return null;
            });
            assertEquals(3, events.deliver());

            Ledger ledger = app.get(Ledger.class);
            assertEquals(List.of("ada", "shipment"), ledger.booked, "the class's interceptor skipped the test order");
            // The class's interceptor is outermost: the skipped order never reaches the method's.
            assertEquals(List.of("test.orders.placed for tenant:acme"), app.get(Stamp.class).stamped,
                "the method's interceptor runs inside the tenant, on orders only");

            assertEquals(3, seen.size(), seen.toString());
            assertTrue(seen.getFirst().startsWith("EVENT Ledger#on test.orders.placed | invocation.context() is for HTTP and"
                + " gRPC calls, but Ledger#on is handling an EVENT, which has no request."), seen.getFirst());
            assertTrue(seen.getLast().startsWith("EVENT Ledger#shipped test.shipments | "), seen.getLast());
            assertEquals(0, httpOnly.get(), "app.useInterceptor(i) without kinds is for routes only");

            String devUi = app.client().get("/_marlin/api/events").body();
            assertTrue(devUi.contains("\"source\":\"Ledger#on\",\"group\":\"ledger\",\"concurrency\":1,\"attempts\":3,"
                + "\"interceptors\":[\"dev.blackmarlin.kafka.chain.ConsumerChainTest (lambda)\","
                + "\"dev.blackmarlin.kafka.chain.SkipTestOrders\",\"dev.blackmarlin.kafka.chain.Stamp\"]"), devUi);
        }
    }
}
