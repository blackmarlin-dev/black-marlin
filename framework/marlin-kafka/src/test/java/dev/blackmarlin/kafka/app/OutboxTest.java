package dev.blackmarlin.kafka.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.kafka.DatabaseOutbox;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.Outbox;
import dev.blackmarlin.kafka.TestEvents;
import dev.blackmarlin.testcontainers.PostgresTestResource;
import dev.blackmarlin.testing.TestApp;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Events published inside transactions go through the outbox in Postgres, then to Kafka. */
class OutboxTest {

    private static TestApp app;
    private static Db db;
    private static Events events;
    private static DatabaseOutbox outbox;
    private static Billing billing;

    @BeforeAll
    static void start() throws Exception {
        // The migration marlin add kafka writes, applied before the relay starts reading.
        Map<String, String> settings = new PostgresTestResource().start(
            Config.load(Path.of("build/no-config"), new String[0], Map.of(), OutboxTest.class.getClassLoader()));
        try (Db setup = Db.builder().url(settings.get("db.url")).user(settings.get("db.user")).password(settings.get("db.password"))
            .build()) {
            setup.update("drop table if exists marlin_outbox");
            String schema = new String(Kafka.class.getResourceAsStream("/dev/blackmarlin/kafka/marlin_outbox.sql").readAllBytes(),
                StandardCharsets.UTF_8);
            for (String statement : schema.replaceAll("(?m)^--.*$", "").split(";")) {
                if (!statement.isBlank()) {
                    setup.update(statement);
                }
            }
        }
        // Small enough that one event can be too large for Kafka, to see it parked.
        app = TestApp.builder(OutboxModule.class).property("marlin.kafka.properties.max.request.size", "4096")
            .property("marlin.kafka.properties.batch.size", "4096").property("marlin.dev.enabled", "true").start();
        db = app.get(Db.class);
        events = app.get(Events.class);
        outbox = app.get(DatabaseOutbox.class);
        billing = app.get(Billing.class);
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void anEventPublishedInACommittedTransactionIsSentAfterTheCommit() throws Exception {
        UUID id = UUID.randomUUID();
        db.inTransaction(() -> {
            events.publish(new OrderPlaced(id, "ada", 100));
            assertEquals(1L, db.queryOne("select count(*) from marlin_outbox where key = ?", r -> r.getLong(1), id.toString())
                .orElseThrow(), "written in the transaction");
            return null;
        });
        Billing.Seen seen = next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        assertEquals(new OrderPlaced(id, "ada", 100), seen.event());
        eventually(() -> count(id.toString()) == 0, "the relay deletes what Kafka acknowledged");
    }

    @Test
    void aRolledBackTransactionPublishesNothing() throws Exception {
        UUID rolledBack = UUID.randomUUID();
        UUID committed = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            events.publish(new OrderPlaced(rolledBack, "ada", 1));
            throw new IllegalStateException("the order failed");
        }));
        db.inTransaction(() -> {
            events.publish(new OrderPlaced(committed, "ada", 2));
            return null;
        });
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(committed));
        assertTrue(billing.seen.stream().noneMatch(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(rolledBack)));
        assertEquals(0, count(rolledBack.toString()));
    }

    @Test
    void oneTransactionsEventsKeepTheirOrderAndHeaders() throws Exception {
        String parcel = "P-" + UUID.randomUUID();
        app.get(TestScope.class).runIn("tenant:acme", () -> db.inTransaction(() -> {
            events.publish(new Shipment.Sent(parcel, "DHL"));
            events.publish(new Shipment.Delivered(parcel));
            return null;
        }));
        Billing.Seen sent = next(s -> s.event() instanceof Shipment.Sent x && x.parcel().equals(parcel));
        Billing.Seen delivered = next(s -> s.event() instanceof Shipment.Delivered x && x.parcel().equals(parcel));
        assertTrue(delivered.context().offset() > sent.context().offset(), "sent in the order they were published");
        assertEquals("Delivered", delivered.context().headers().get(Kafka.TYPE_HEADER));
        assertEquals("acme", delivered.context().tenant());
        assertEquals("tenant:acme", delivered.tenant(), "the consumer ran for the tenant that published");
    }

    @Test
    void anEventKafkaWontTakeIsParkedAndTheRestGoOn() throws Exception {
        UUID big = UUID.randomUUID();
        UUID after = UUID.randomUUID();
        db.inTransaction(() -> {
            events.publish(new OrderPlaced(big, "x".repeat(8_000), 1));
            events.publish(new OrderPlaced(after, "ada", 2));
            return null;
        });
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(after));
        eventually(() -> outbox.parked(100).stream().anyMatch(e -> big.toString().equals(e.key())), "the large event is parked");
        Outbox.Entry parked = outbox.parked(100).stream().filter(e -> big.toString().equals(e.key())).findFirst().orElseThrow();
        assertTrue(parked.error().startsWith("RecordTooLargeException"), parked.error());
        assertEquals(1, parked.attempts());

        Thread.sleep(1_100);   // past the stats cache
        Health health = outbox.check();
        assertTrue(health.isUp(), "parked events don't take the app out of service");
        assertTrue((long) health.details().get("parked") >= 1, health.toString());

        assertTrue(outbox.remove(parked.id()));
        assertFalse(outbox.remove(parked.id()), "already gone");
        assertEquals(0, count(big.toString()));
    }

    @Test
    void retryingAParkedEventSendsItAgain() throws Exception {
        UUID id = UUID.randomUUID();
        long parkedId = db.queryOne("insert into marlin_outbox (topic, key, headers, payload, added_at, attempts, error, parked_at)"
            + " values ('test.orders.placed', ?, '{}', ?, now(), 1, 'RecordTooLargeException: too large', now()) returning id",
            r -> r.getLong(1), id.toString(),
            ("{\"orderId\":\"" + id + "\",\"customer\":\"ada\",\"cents\":3}").getBytes(StandardCharsets.UTF_8)).orElseThrow();
        assertTrue(outbox.retry(parkedId));
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        eventually(() -> count(id.toString()) == 0, "sent and deleted");
    }

    @Test
    void theRelayWaitsWhileAnotherInstanceHoldsIt() throws Exception {
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        // Another instance's relay, mid-batch.
        Thread other = Thread.ofVirtual().start(() -> db.inTransaction(() -> {
            db.queryOne("select 1 from pg_advisory_xact_lock(?)", r -> 1, DatabaseOutbox.RELAY_LOCK);
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        assertTrue(held.await(10, TimeUnit.SECONDS));
        UUID id = UUID.randomUUID();
        db.inTransaction(() -> {
            events.publish(new OrderPlaced(id, "ada", 5));
            return null;
        });
        Thread.sleep(1_500);
        assertEquals(1, count(id.toString()), "this instance left it to the holder");
        release.countDown();
        other.join();
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        eventually(() -> count(id.toString()) == 0, "sent once the lock was free");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDevUiShowsTopicsLagTheOutboxAndDeadLetters() throws Exception {
        UUID broken = UUID.randomUUID();
        events.publish(new OrderPlaced(broken, "broken", 1));
        eventually(() -> app.client().get("/_marlin/api/events/dead-letters?topic=test.orders.placed").body().contains(broken.toString()),
            "the dead letter shows");

        Map<String, Object> body = (Map<String, Object>) app.client().get("/_marlin/api/events").json();
        assertEquals("kafka", body.get("mode"));
        assertEquals(null, body.get("lagError"), body.toString());
        List<Map<String, Object>> topics = (List<Map<String, Object>>) body.get("topics");
        Map<String, Object> placed = topics.stream().filter(t -> "test.orders.placed".equals(t.get("topic"))).findFirst().orElseThrow();
        Map<String, Object> consumer = ((List<Map<String, Object>>) placed.get("consumers")).getFirst();
        assertEquals("Billing#on", consumer.get("source"));
        assertEquals("kafka-tests", consumer.get("group"));
        assertTrue(consumer.get("lag") instanceof Number, "lag is read from Kafka: " + consumer);
        Map<String, Object> outbox = (Map<String, Object>) body.get("outbox");
        assertEquals("DatabaseOutbox", outbox.get("store"));

        Map<String, Object> letters = (Map<String, Object>) app.client()
            .get("/_marlin/api/events/dead-letters?topic=test.orders.placed").json();
        assertEquals("test.orders.placed.dlt", letters.get("topic"));
        Map<String, Object> letter = ((List<Map<String, Object>>) letters.get("letters")).stream()
            .filter(l -> broken.toString().equals(l.get("key"))).findFirst().orElseThrow();
        assertEquals("3", letter.get("attempts"));
        assertTrue(((String) letter.get("error")).contains("billing is down for broken"), letter.toString());

        assertEquals(403, app.client().post("/_marlin/api/events/remove?id=1", null).status(), "actions need the Dev UI's header");
        assertEquals(404, app.client().withHeader("X-Marlin-Dev", "1").post("/_marlin/api/events/remove?id=999999", null).status());
        assertEquals(404, app.client().get("/_marlin/api/events/dead-letters?topic=nope").status());
    }

    @Test
    void outsideATransactionPublishSendsAtOnce() throws Exception {
        UUID id = UUID.randomUUID();
        events.publish(new OrderPlaced(id, "ada", 4));
        assertEquals(0, count(id.toString()), "never in the outbox");
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
    }

    @Test
    void testEventsShowWhatATransactionPublishedOnceItCommits() throws Exception {
        TestEvents test = new TestEvents();
        try (TestApp other = TestApp.builder(OutboxModule.class).property("marlin.test.kafka.enabled", "false")
            .override(Events.class, test).start()) {
            Db otherDb = other.get(Db.class);
            Events otherEvents = other.get(Events.class);
            UUID rolledBack = UUID.randomUUID();
            assertThrows(IllegalStateException.class, () -> otherDb.inTransaction(() -> {
                otherEvents.publish(new OrderPlaced(rolledBack, "ada", 1));
                throw new IllegalStateException("the order failed");
            }));
            test.assertNothingPublished();
            UUID committed = UUID.randomUUID();
            otherDb.inTransaction(() -> {
                otherEvents.publish(new OrderPlaced(committed, "ada", 2));
                assertTrue(test.published().isEmpty(), "not before the commit");
                return null;
            });
            test.assertPublished(OrderPlaced.class, o -> o.orderId().equals(committed));
        }
    }

    private static long count(String key) {
        return db.queryOne("select count(*) from marlin_outbox where key = ?", r -> r.getLong(1), key).orElseThrow();
    }

    private static void eventually(BooleanSupplier condition, String what) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < until) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Not within 30 s: " + what);
    }

    /** The next thing a consumer saw that matches, within 30 seconds. */
    private static Billing.Seen next(Predicate<Billing.Seen> matching) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        List<Billing.Seen> others = new ArrayList<>();
        try {
            while (System.nanoTime() < until) {
                Billing.Seen s = billing.seen.poll(200, TimeUnit.MILLISECONDS);
                if (s != null && matching.test(s)) {
                    return s;
                }
                if (s != null) {
                    others.add(s);
                }
            }
        } finally {
            billing.seen.addAll(others);
        }
        throw new AssertionError("No consumer saw a matching event within 30 s.");
    }
}
