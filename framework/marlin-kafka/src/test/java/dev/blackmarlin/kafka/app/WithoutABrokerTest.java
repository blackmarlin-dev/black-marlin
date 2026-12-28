package dev.blackmarlin.kafka.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.Outbox;
import dev.blackmarlin.kafka.TestEvents;
import dev.blackmarlin.testing.TestApp;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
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
    void testEventsDeliversInTheTraceTheEventWasPublishedIn() throws Exception {
        TestEvents events = new TestEvents();
        try (TestApp app = TestApp.builder(AppModule.class).property("marlin.test.kafka.enabled", "false")
            .override(Events.class, events).start()) {
            dev.blackmarlin.core.tracing.TraceContext trace = dev.blackmarlin.core.tracing.TraceContext.start();
            dev.blackmarlin.core.tracing.TraceContext.runIn(trace, () -> {
                app.get(Events.class).publish(new OrderPlaced(UUID.randomUUID(), "ada", 10));
                return null;
            });
            events.deliver();
            Billing.Seen seen = app.get(Billing.class).seen.poll();
            assertEquals(trace.traceId(), seen.trace().traceId());
            assertEquals(trace.spanId(), seen.trace().parentId());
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
    void theRelayKeepsEventsKafkaCantTakeYet() throws Exception {
        java.util.concurrent.BlockingQueue<Outbox.Delivery> deliveries = new java.util.concurrent.LinkedBlockingQueue<>();
        Outbox.Entry entry = new Outbox.Entry(7, "test.orders.placed", "k", Map.of(), "{}".getBytes(StandardCharsets.UTF_8),
            Instant.now(), 0, null, null);
        Outbox one = new Outbox() {
            public boolean inTransaction() {
                return false;
            }

            public void add(NewEvent event) {
            }

            public void afterCommit(Runnable action) {
                action.run();
            }

            public int relay(int limit, Function<List<Entry>, Delivery> send) {
                deliveries.add(send.apply(List.of(entry)));
                return 1;
            }

            public Stats stats() {
                return new Stats(1, Optional.empty(), 0);
            }

            public List<Entry> parked(int limit) {
                return List.of();
            }

            public boolean retry(long id) {
                return false;
            }

            public boolean remove(long id) {
                return false;
            }
        };
        Config config = Config.load(Path.of("build/no-config"), new String[] {"--marlin.kafka.bootstrap-servers=localhost:1",
            "--marlin.kafka.send-timeout=1s", "--marlin.kafka.create-topics=true"}, Map.of(), getClass().getClassLoader());
        Kafka kafka = Kafka.builder().fromConfig(config).outbox(one).build();
        kafka.onStart();
        try {
            Outbox.Delivery d = deliveries.poll(30, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(d != null, "the relay ran");
            assertTrue(d.sent().isEmpty() && d.parked().isEmpty(), d.toString());
            assertTrue(d.failed().get(7L).contains("Couldn't reach Kafka at localhost:1"), d.toString());
        } finally {
            kafka.onStop();
        }
    }

    @Test
    void theBrokersMustBeSet() {
        ConfigException e = assertThrows(ConfigException.class, () -> Kafka.builder().build());
        assertTrue(e.getMessage().contains("bootstrap servers"), e.getMessage());
    }
}
