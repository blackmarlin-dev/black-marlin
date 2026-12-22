package dev.blackmarlin.tests.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import dev.blackmarlin.mongo.ChangeStreamRunner;
import dev.blackmarlin.mongo.ChangeStreams;
import dev.blackmarlin.mongo.DocumentChange;
import dev.blackmarlin.mongo.DocumentChange.Operation;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.tests.mongo.app.ChangesTestModule;
import dev.blackmarlin.tests.mongo.app.Customer;
import dev.blackmarlin.tests.mongo.app.Customer_Codec;
import dev.blackmarlin.tests.mongo.app.Label;
import dev.blackmarlin.tests.mongo.app.Label_Codec;
import dev.blackmarlin.tests.mongo.app.M2Order;
import dev.blackmarlin.tests.mongo.app.M2Order_Codec;
import dev.blackmarlin.tests.mongo.app.Note;
import dev.blackmarlin.tests.mongo.app.Note_Codec;
import dev.blackmarlin.tests.mongo.app.Order;
import dev.blackmarlin.tests.mongo.app.OrderChanges;
import dev.blackmarlin.tests.mongo.app.Order_Codec;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** @OnChange listeners on a real replica set (ADR 0047 M3): delivery, position, retries and the lease. */
@EnabledIf("dev.blackmarlin.tests.mongo.Docker#available")
class ChangeStreamsTest {
    private static final Duration WAIT = Duration.ofSeconds(20);

    /** The next change in {@code queue} that {@code match} accepts; earlier ones are dropped. */
    static <T> DocumentChange<T> await(BlockingQueue<DocumentChange<T>> queue, Predicate<DocumentChange<T>> match)
        throws InterruptedException {
        long end = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < end) {
            DocumentChange<T> change = queue.poll(200, TimeUnit.MILLISECONDS);
            if (change != null && match.test(change)) {
                return change;
            }
        }
        throw new AssertionError("No matching change arrived within " + WAIT.toSeconds() + " s");
    }

    /** Waits until the listener's stream is open: it saves a position once its first read returns. */
    static void awaitOpen(Mongo mongo, String name) throws InterruptedException {
        long end = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < end) {
            var state = mongo.database().getCollection(ChangeStreamRunner.STATE).find(Filters.eq("_id", name)).first();
            if (state != null && state.get("token") != null) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError(name + " didn't open its change stream within " + WAIT.toSeconds() + " s");
    }

    static Order order(String email) {
        return new Order(new ObjectId(), email, Order.State.OPEN, Instant.now(), null, List.of());
    }

    static void insert(Mongo mongo, Order order) {
        mongo.database().getCollection("orders").insertOne(Order_Codec.INSTANCE.toDocument(order));
    }

    @Nested
    @MarlinTest(ChangesTestModule.class)
    class Listeners {

        @Test
        void insertsUpdatesAndDeletesReachTheListener(OrderChanges changes, Mongo mongo) throws Exception {
            awaitOpen(mongo, "OrderChanges#order");
            Order order = order("listen-" + UUID.randomUUID() + "@example.com");
            insert(mongo, order);
            DocumentChange<Order> inserted = await(changes.orders, c -> order.id().equals(c.id()));
            assertEquals(Operation.INSERT, inserted.operation());
            assertEquals(order.email(), inserted.document().email());
            assertTrue(inserted.changedFields().isEmpty());

            mongo.database().getCollection("orders").updateOne(Filters.eq("_id", order.id()), Updates.set("status", "CLOSED"));
            DocumentChange<Order> updated = await(changes.orders, c -> order.id().equals(c.id()));
            assertEquals(Operation.UPDATE, updated.operation());
            assertEquals(List.of("status"), updated.changedFields());
            assertEquals(Order.State.CLOSED, updated.document().status(), "an update carries the document as it is now");

            mongo.database().getCollection("orders").deleteOne(Filters.eq("_id", order.id()));
            DocumentChange<Order> deleted = await(changes.orders, c -> order.id().equals(c.id()));
            assertEquals(Operation.DELETE, deleted.operation());
            assertNull(deleted.document(), "a deleted document is gone; its id is what's left");
            assertNotNull(deleted.at());
        }

        @Test
        void aListenerGetsOnlyItsOperationsWithReferencesLoaded(OrderChanges changes, Mongo mongo) throws Exception {
            awaitOpen(mongo, "OrderChanges#m2");
            Customer ada = new Customer(new ObjectId(), "Ada", "acme");
            mongo.database().getCollection("customers").insertOne(Customer_Codec.INSTANCE.toDocument(ada));
            M2Order order = new M2Order(new ObjectId(), "OPEN", ada, Instant.now(), Instant.now(), "ada", "ada", null, "acme", 0);
            var collection = mongo.database().getCollection("m2_orders");
            collection.insertOne(M2Order_Codec.INSTANCE.toDocument(order));
            collection.updateOne(Filters.eq("_id", order.id()), Updates.set("status", "PAID"));
            M2Order second = new M2Order(new ObjectId(), "OPEN", null, Instant.now(), Instant.now(), "ada", "ada", null, "acme", 0);
            collection.insertOne(M2Order_Codec.INSTANCE.toDocument(second));

            DocumentChange<M2Order> inserted = await(changes.inserted, c -> order.id().equals(c.id()));
            assertEquals("Ada", inserted.document().customer().name(), "@Ref targets are loaded as a repository read loads them");
            DocumentChange<M2Order> next = await(changes.inserted, c -> second.id().equals(c.id()) || order.id().equals(c.id()));
            assertEquals(second.id(), next.id(), "the update of the first order isn't an INSERT, so the listener never saw it");
        }

        @Test
        void aFailingListenerIsTriedAgain(OrderChanges changes, Mongo mongo) throws Exception {
            awaitOpen(mongo, "OrderChanges#note");
            Note note = new Note(new ObjectId(), "try again");
            mongo.database().getCollection("notes").insertOne(Note_Codec.INSTANCE.toDocument(note));
            DocumentChange<Note> delivered = await(changes.notes, c -> note.id().equals(c.id()));
            assertEquals("try again", delivered.document().text());
        }
    }

    @Nested
    @MarlinTest(value = ChangesTestModule.class, properties = "marlin.mongo.changes.enabled=false")
    class SwitchedOff {

        @Test
        void noListenerRuns(OrderChanges changes, Mongo mongo) throws Exception {
            String name = "OrderChanges#order";
            var state = mongo.database().getCollection(ChangeStreamRunner.STATE);
            Order order = order("off-" + UUID.randomUUID() + "@example.com");
            insert(mongo, order);
            Thread.sleep(1_500);
            assertTrue(changes.orders.stream().noneMatch(c -> order.id().equals(c.id())), changes.orders.toString());
            var saved = state.find(Filters.eq("_id", name)).first();
            assertTrue(saved == null || saved.get("owner") == null, "nothing on this instance took the lease: " + saved);
        }
    }

    /** The runner on its own, with listeners the tests define. */
    @Nested
    @MarlinTest(ChangesTestModule.class)
    class Runner {

        static ChangeStreams.Definition<Order> listener(String name, ChangeStreams.Handler<Order> handler, int attempts) {
            return new ChangeStreams.Definition<>("orders", Order_Codec.INSTANCE, handler, name,
                EnumSet.of(Operation.INSERT), attempts);
        }

        @Test
        void aNewListenerSeesAWriteMadeAsSoonAsItStarts(Mongo mongo) throws Exception {
            String name = "first-run-" + UUID.randomUUID();
            BlockingQueue<DocumentChange<Order>> seen = new LinkedBlockingQueue<>();
            Order right = order("right-away-" + UUID.randomUUID() + "@example.com");
            var state = mongo.database().getCollection(ChangeStreamRunner.STATE);
            // Another instance holds the lease without having saved a position, so this one's stream opens only later.
            state.insertOne(new org.bson.Document("_id", name).append("owner", "another-instance")
                .append("leaseUntil", java.util.Date.from(Instant.now().plusSeconds(60))));
            try (var runner = new ChangeStreamRunner(mongo, List.of(listener(name, seen::add, 1)), Duration.ofSeconds(3))) {
                runner.start();
                insert(mongo, right);
                state.updateOne(Filters.eq("_id", name), Updates.set("owner", null));
                assertEquals(right.id(), await(seen, c -> true).id(), "it starts from when start() ran, not when its stream opened");
            }
        }

        @Test
        void theIdHasTheRecordsIdTypeForEveryOperation(Mongo mongo) throws Exception {
            String name = "uuid-" + UUID.randomUUID();
            BlockingQueue<DocumentChange<Label>> seen = new LinkedBlockingQueue<>();
            var labels = new ChangeStreams.Definition<>("labels", Label_Codec.INSTANCE, seen::add, name,
                EnumSet.of(Operation.INSERT, Operation.DELETE), 1);
            Label label = new Label(UUID.randomUUID(), "urgent");
            try (var runner = new ChangeStreamRunner(mongo, List.of(labels), Duration.ofSeconds(3))) {
                runner.start();
                var collection = mongo.database().getCollection("labels");
                collection.insertOne(Label_Codec.INSTANCE.toDocument(label));
                collection.deleteOne(Filters.eq("_id", label.id().toString()));
                DocumentChange<Label> inserted = await(seen, c -> true);
                assertEquals(label.id(), inserted.id(), "a UUID, not the string MongoDB stores");
                assertEquals(label, inserted.document());
                DocumentChange<Label> deleted = await(seen, c -> true);
                assertEquals(Operation.DELETE, deleted.operation());
                assertEquals(label.id(), deleted.id());
            }
        }

        @Test
        void aRestartedListenerResumesWhereItStopped(Mongo mongo) throws Exception {
            String name = "resume-" + UUID.randomUUID();
            BlockingQueue<DocumentChange<Order>> seen = new LinkedBlockingQueue<>();
            Order before = order("before-" + UUID.randomUUID() + "@example.com");
            Order whileStopped = order("stopped-" + UUID.randomUUID() + "@example.com");
            try (var runner = new ChangeStreamRunner(mongo, List.of(listener(name, seen::add, 1)), Duration.ofSeconds(3))) {
                runner.start();
                awaitOpen(mongo, name);
                insert(mongo, before);
                await(seen, c -> before.id().equals(c.id()));
            }
            insert(mongo, whileStopped);
            BlockingQueue<DocumentChange<Order>> after = new LinkedBlockingQueue<>();
            try (var runner = new ChangeStreamRunner(mongo, List.of(listener(name, after::add, 1)), Duration.ofSeconds(3))) {
                runner.start();
                DocumentChange<Order> first = await(after, c -> true);
                assertEquals(whileStopped.id(), first.id(), "it picks up the change made while it was stopped, and not the one before");
            }
        }

        @Test
        void aChangeThatKeepsFailingIsSkippedAndTheNextDelivered(Mongo mongo) throws Exception {
            String name = "skip-" + UUID.randomUUID();
            Order bad = order("bad-" + UUID.randomUUID() + "@example.com");
            Order good = order("good-" + UUID.randomUUID() + "@example.com");
            BlockingQueue<DocumentChange<Order>> seen = new LinkedBlockingQueue<>();
            ChangeStreams.Handler<Order> handler = change -> {
                if (bad.id().equals(change.id())) {
                    throw new IllegalStateException("always fails");
                }
                seen.add(change);
            };
            try (var runner = new ChangeStreamRunner(mongo, List.of(listener(name, handler, 1)), Duration.ofSeconds(3))) {
                runner.start();
                awaitOpen(mongo, name);
                insert(mongo, bad);
                insert(mongo, good);
                assertEquals(good.id(), await(seen, c -> true).id());
            }
        }

        @Test
        void oneInstanceRunsAListenerAndAnotherTakesOverWhenItStops(Mongo mongo) throws Exception {
            String name = "lease-" + UUID.randomUUID();
            BlockingQueue<DocumentChange<Order>> first = new LinkedBlockingQueue<>();
            BlockingQueue<DocumentChange<Order>> second = new LinkedBlockingQueue<>();
            var one = new ChangeStreamRunner(mongo, List.of(listener(name, first::add, 1)), Duration.ofSeconds(3));
            one.start();
            awaitOpen(mongo, name);
            try (var two = new ChangeStreamRunner(mongo, List.of(listener(name, second::add, 1)), Duration.ofSeconds(3))) {
                two.start();
                Order shared = order("shared-" + UUID.randomUUID() + "@example.com");
                insert(mongo, shared);
                await(first, c -> shared.id().equals(c.id()));
                Thread.sleep(1_500);
                assertTrue(second.isEmpty(), "the second instance waits while the first holds the lease: " + second);

                one.close();
                Order handedOver = order("handed-" + UUID.randomUUID() + "@example.com");
                insert(mongo, handedOver);
                DocumentChange<Order> taken = await(second, c -> true);
                assertEquals(handedOver.id(), taken.id(), "the second instance resumes from the first one's position");
                assertTrue(first.stream().noneMatch(c -> handedOver.id().equals(c.id())), "the first instance stopped before the change");
            } finally {
                one.close();
            }
        }
    }
}
