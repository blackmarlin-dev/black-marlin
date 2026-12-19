package dev.blackmarlin.kafka.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.TestEvents;
import dev.blackmarlin.testing.TestApp;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** TestEvents, the transaction guard and settings: nothing here talks to Kafka. */
class WithoutABrokerTest {

    @Test
    void testEventsKeepsWhatsPublishedAndDeliversIt() throws Exception {
        TestEvents events = new TestEvents();
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.test.kafka.enabled", "false")
            .override(Events.class, events).start()) {
            UUID id = UUID.randomUUID();
            app.get(TestScope.class).runIn("tenant:acme", () -> {
                app.get(Events.class).publish(new OrderPlaced(id, "ada", 10));
                return null;
            });
            OrderPlaced placed = events.assertPublished(OrderPlaced.class, e -> e.orderId().equals(id));
            assertEquals("ada", placed.customer());
            assertEquals(id.toString(), events.published().getFirst().key());

            assertEquals(1, events.deliver());
            Billing.Seen seen = app.get(Billing.class).seen.poll();
            assertEquals(placed, seen.event());
            assertEquals("tenant:acme", seen.tenant());
            assertEquals(0, events.deliver(), "each event is delivered once");
        }
    }

    @Test
    void testEventsFailsWithWhatWasPublished() {
        TestEvents events = new TestEvents();
        events.publish(new Shipment.Delivered("P-1"));
        AssertionError e = assertThrows(AssertionError.class, () -> events.assertPublished(OrderPlaced.class, o -> true));
        assertTrue(e.getMessage().contains("No OrderPlaced matching was published. Published: [test.shipments Delivered[parcel=P-1]]"),
            e.getMessage());
    }

    @Test
    void publishingInsideATransactionNeedsAnOutbox() {
        Kafka kafka = Kafka.builder().property("bootstrap.servers", "localhost:1").build();
        Transactions open = new Transactions() {
            @Override
            public <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X {
                return work.run();
            }

            @Override
            public boolean active() {
                return true;
            }
        };
        kafka.attach(List.of(), List.of(open), null);
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> kafka.publish(new OrderPlaced(UUID.randomUUID(), "ada", 1)));
        assertTrue(e.getMessage().contains("ran inside a transaction, and Kafka has no outbox"), e.getMessage());
    }

    @Test
    void theBrokersMustBeSet() {
        ConfigException e = assertThrows(ConfigException.class, () -> Kafka.builder().build());
        assertTrue(e.getMessage().contains("bootstrap servers"), e.getMessage());
    }
}
