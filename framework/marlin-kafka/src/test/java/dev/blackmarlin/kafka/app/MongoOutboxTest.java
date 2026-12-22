package dev.blackmarlin.kafka.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.MongoOutbox;
import dev.blackmarlin.kafka.Outbox;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.testing.TestApp;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.bson.Document;
import org.bson.types.Binary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Events published inside MongoDB transactions go through the outbox in MongoDB, then to Kafka. */
class MongoOutboxTest {

    private static TestApp app;
    private static Mongo mongo;
    private static Events events;
    private static MongoOutbox outbox;
    private static Billing billing;

    @BeforeAll
    static void start() {
        // Small enough that one event can be too large for Kafka, to see it parked.
        app = TestApp.builder(MongoOutboxModule.class).property("marlin.test.mongo.enabled", "true")
            .property("marlin.kafka.properties.max.request.size", "4096").property("marlin.kafka.properties.batch.size", "4096")
            .property("marlin.dev.enabled", "true").start();
        mongo = app.get(Mongo.class);
        events = app.get(Events.class);
        outbox = app.get(MongoOutbox.class);
        billing = app.get(Billing.class);
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
    }

    @Test
    void anEventPublishedInACommittedTransactionIsSentWithTheDocumentsBesideIt() throws Exception {
        UUID id = UUID.randomUUID();
        mongo.inTransaction(() -> {
            mongo.database().getCollection("payments").insertOne(mongo.session(), new Document("order", id.toString()));
            events.publish(new OrderPlaced(id, "ada", 100));
            assertEquals(1, outboxed().countDocuments(mongo.session(), Filters.eq("key", id.toString())), "written in the transaction");
            assertEquals(0, outboxed().countDocuments(Filters.eq("key", id.toString())), "and not seen outside it before the commit");
            return null;
        });
        assertEquals(1, mongo.database().getCollection("payments").countDocuments(Filters.eq("order", id.toString())));
        Billing.Seen seen = next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        assertEquals(new OrderPlaced(id, "ada", 100), seen.event());
        eventually(() -> count(id.toString()) == 0, "the relay deletes what Kafka acknowledged");
    }

    @Test
    void aRolledBackTransactionPublishesNothing() throws Exception {
        UUID rolledBack = UUID.randomUUID();
        UUID committed = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> mongo.inTransaction(() -> {
            events.publish(new OrderPlaced(rolledBack, "ada", 1));
            throw new IllegalStateException("the order failed");
        }));
        mongo.inTransaction(() -> {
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
        app.get(TestScope.class).runIn("tenant:acme", () -> mongo.inTransaction(() -> {
            events.publish(new Shipment.Sent(parcel, "DHL"));
            events.publish(new Shipment.Delivered(parcel));
            return null;
        }));
        Billing.Seen sent = next(s -> s.event() instanceof Shipment.Sent x && x.parcel().equals(parcel));
        Billing.Seen delivered = next(s -> s.event() instanceof Shipment.Delivered x && x.parcel().equals(parcel));
        assertTrue(delivered.context().offset() > sent.context().offset(), "sent in the order they were published");
        assertEquals("Delivered", delivered.context().headers().get(Kafka.TYPE_HEADER));
        assertEquals("acme", delivered.context().tenant());
    }

    @Test
    void anEventKafkaWontTakeIsParkedNumberedAndTheRestGoOn() throws Exception {
        UUID big = UUID.randomUUID();
        UUID after = UUID.randomUUID();
        mongo.inTransaction(() -> {
            events.publish(new OrderPlaced(big, "x".repeat(8_000), 1));
            events.publish(new OrderPlaced(after, "ada", 2));
            return null;
        });
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(after));
        eventually(() -> outbox.parked(100).stream().anyMatch(e -> big.toString().equals(e.key())), "the large event is parked");
        Outbox.Entry parked = outbox.parked(100).stream().filter(e -> big.toString().equals(e.key())).findFirst().orElseThrow();
        assertTrue(parked.error().startsWith("RecordTooLargeException"), parked.error());
        assertEquals(1, parked.attempts());
        assertTrue(parked.id() > 0, "the relay numbered it");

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
        long seq = 1_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
        outboxed().insertOne(new Document("topic", "test.orders.placed").append("key", id.toString())
            .append("headers", new Document()).append("payload", new Binary(
                ("{\"orderId\":\"" + id + "\",\"customer\":\"ada\",\"cents\":3}").getBytes(StandardCharsets.UTF_8)))
            .append("addedAt", new Date()).append("attempts", 1).append("error", "RecordTooLargeException: too large")
            .append("parkedAt", new Date()).append("seq", seq));
        assertTrue(outbox.retry(seq));
        assertFalse(outbox.retry(seq), "no longer parked");
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        eventually(() -> count(id.toString()) == 0, "sent and deleted");
    }

    @Test
    void theRelayWaitsWhileAnotherInstanceHoldsTheLease() throws Exception {
        MongoCollection<Document> leases = mongo.database().getCollection(MongoOutbox.LEASE);
        leases.updateOne(Filters.eq("_id", "relay"), Updates.combine(Updates.set("owner", "another-instance"),
            Updates.set("leaseUntil", Date.from(Instant.now().plusSeconds(60)))), new UpdateOptions().upsert(true));
        UUID id = UUID.randomUUID();
        try {
            mongo.inTransaction(() -> {
                events.publish(new OrderPlaced(id, "ada", 5));
                return null;
            });
            Thread.sleep(1_500);
            assertEquals(1, count(id.toString()), "this instance left it to the holder");
        } finally {
            // The other instance stops and gives the lease up.
            leases.updateOne(Filters.eq("_id", "relay"), Updates.combine(Updates.set("owner", null),
                Updates.set("leaseUntil", new Date(0))));
        }
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
        eventually(() -> count(id.toString()) == 0, "sent once the lease was free");
    }

    @Test
    void theCollectionAndItsIndexesAreCreatedBeforeTheAppListens() {
        List<String> indexes = outboxed().listIndexes().map(i -> i.getString("name")).into(new ArrayList<>());
        assertTrue(indexes.containsAll(List.of("marlin_outbox_waiting", "marlin_outbox_seq")), indexes.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDevUiNamesTheStore() {
        Map<String, Object> body = (Map<String, Object>) app.client().get("/_marlin/api/events").json();
        assertEquals("MongoOutbox", ((Map<String, Object>) body.get("outbox")).get("store"), body.toString());
    }

    @Test
    void outsideATransactionPublishSendsAtOnce() throws Exception {
        UUID id = UUID.randomUUID();
        events.publish(new OrderPlaced(id, "ada", 4));
        assertEquals(0, count(id.toString()), "never in the outbox");
        next(s -> s.event() instanceof OrderPlaced o && o.orderId().equals(id));
    }

    private static MongoCollection<Document> outboxed() {
        return mongo.database().getCollection(MongoOutbox.COLLECTION);
    }

    private static long count(String key) {
        return outboxed().countDocuments(Filters.eq("key", key));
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
