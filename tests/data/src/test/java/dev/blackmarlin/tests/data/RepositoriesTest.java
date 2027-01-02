package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.ValidationException;
import dev.blackmarlin.core.validation.Violation;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Sort;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Event;
import dev.blackmarlin.tests.data.app.Events;
import dev.blackmarlin.tests.data.app.Order;
import dev.blackmarlin.tests.data.app.Order.Status;
import dev.blackmarlin.tests.data.app.Orders;
import dev.blackmarlin.tests.data.app.Profile;
import dev.blackmarlin.tests.data.app.Profiles;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Generated repositories on Postgres: CRUD, derived queries, @Query, paging, locking and batches. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class RepositoriesTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from orders");
        db.update("delete from events");
    }

    @Test
    void insertFillsIdTimestampsAndVersion(Orders orders) {
        Order saved = orders.insert(Order.of("A-1", "ada@example.com", Status.NEW, "12.50"));
        assertEquals(7, saved.id().version(), "a UUIDv7 id");
        assertEquals(0, saved.version());
        assertTrue(saved.createdAt() != null && saved.updatedAt() != null, saved.toString());
        assertEquals(saved, orders.getById(saved.id()));
        assertEquals(new BigDecimal("12.50"), orders.findById(saved.id()).orElseThrow().total());
        assertTrue(orders.existsById(saved.id()));
        assertEquals(1, orders.count());
    }

    @Test
    void aRowsOwnCreationTimeIsKeptAndAMissingOneIsNow(Orders orders) {
        Instant imported = Instant.parse("2024-03-01T09:30:00Z");
        Order given = new Order(null, "A-2", "bo@example.com", Status.NEW, new BigDecimal("1.00"), List.of(), null, 0, imported, null);
        assertEquals(imported, orders.insert(given).createdAt());

        Instant before = Instant.now().minusSeconds(60);
        List<Order> batch = orders.insertAll(List.of(
            new Order(null, "B-1", "cy@example.com", Status.NEW, new BigDecimal("2.00"), List.of(), null, 0, imported, null),
            Order.of("B-2", "cy@example.com", Status.NEW, "3.00")));
        assertEquals(imported, batch.get(0).createdAt(), "a batch row's own time");
        assertTrue(batch.get(1).createdAt().isAfter(before), "a batch row without one gets now(): " + batch.get(1));

        UUID id = UUID.randomUUID();
        Order upserted = orders.upsert(new Order(id, "C-1", "di@example.com", Status.NEW, new BigDecimal("4.00"), List.of(), null, 0,
            imported, null));
        assertEquals(imported, upserted.createdAt());
        assertTrue(orders.upsert(Order.of("C-2", "di@example.com", Status.NEW, "5.00")).createdAt().isAfter(before));
    }

    @Test
    void jsonColumnsReadAsMapsAndLists(Profiles profiles) {
        var settings = new java.util.LinkedHashMap<String, Object>();
        settings.put("theme", "dark");
        settings.put("pageSize", 50L);
        settings.put("beta", java.util.List.of("search"));
        var addresses = java.util.List.of(new Order.Address("1 Main St", "Lagos"), new Order.Address("2 Bay Rd", "Accra"));

        Profile saved = profiles.insert(new Profile(null, settings, addresses, java.util.Map.of("pin", "4242")));
        Profile read = profiles.findById(saved.id()).orElseThrow();

        assertEquals(settings, read.settings());
        assertEquals(addresses, read.addresses(), "list items read as records, not maps");
        assertEquals(java.util.Map.of("pin", "4242"), read.secrets());
        assertEquals(null, profiles.insert(new Profile(null, null, null, null)).settings());
    }

    @Test
    void nullsAndJsonCostOneRoundTripEach(Orders orders) {
        // A parameter without a type makes Postgres' driver describe the statement, and every later
        // run of it then sends an extra Sync and waits for it (ADR 0046, phase 4).
        Order order = orders.insert(Order.of("R-1", "ed@example.com", Status.NEW, "1.00"));
        java.util.concurrent.atomic.AtomicInteger syncs = new java.util.concurrent.atomic.AtomicInteger();
        java.util.logging.Logger driver = java.util.logging.Logger.getLogger("org.postgresql");
        java.util.logging.Level level = driver.getLevel();
        java.util.logging.Handler counter = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                if (record.getMessage() != null && record.getMessage().contains("FE=> Sync")) {
                    syncs.incrementAndGet();
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        // Warm up: the driver prepares a statement on the server after a few runs.
        for (int i = 0; i < 6; i++) {
            order = orders.update(i % 2 == 0 ? order.withTotal("2.00") : withShipTo(order));
            orders.insert(Order.of("W-" + i, "ed@example.com", Status.NEW, "1.00"));
        }
        driver.addHandler(counter);
        driver.setLevel(java.util.logging.Level.ALL);
        try {
            for (int i = 0; i < 10; i++) {
                // ship_to alternates between null and JSON.
                order = orders.update(i % 2 == 0 ? order.withTotal("3.00") : withShipTo(order));
                orders.insert(Order.of("X-" + i, "ed@example.com", Status.NEW, "1.00"));
            }
        } finally {
            driver.setLevel(level);
            driver.removeHandler(counter);
        }
        assertEquals(20, syncs.get(), "10 updates and 10 inserts, one round trip each");
    }

    private static Order withShipTo(Order o) {
        return new Order(o.id(), o.reference(), o.customerEmail(), o.status(), o.total(), o.tags(),
            new Order.Address("1 Main St", "Lagos"), o.version(), o.createdAt(), o.updatedAt());
    }

    @Test
    void missingRowsAre404(Orders orders) {
        UUID id = UUID.randomUUID();
        HttpStatusException missing = assertThrows(HttpStatusException.class, () -> orders.getById(id));
        assertEquals(404, missing.status());
        assertTrue(missing.getMessage().contains("No Order with id " + id), missing.getMessage());
        assertFalse(orders.deleteById(id));
    }

    @Test
    void updateChecksTheVersion(Orders orders) {
        Order saved = orders.insert(Order.of("A-2", "ada@example.com", Status.NEW, "10.00"));
        Order paid = orders.update(saved.withStatus(Status.PAID));
        assertEquals(1, paid.version());
        assertEquals(Status.PAID, paid.status());
        assertTrue(!paid.updatedAt().isBefore(saved.updatedAt()));
        assertEquals(saved.createdAt(), paid.createdAt(), "created_at doesn't change");

        HttpStatusException stale = assertThrows(HttpStatusException.class, () -> orders.update(saved.withTotal("99.00")));
        assertEquals(409, stale.status());
        assertTrue(stale.getMessage().contains("changed by someone else"), stale.getMessage());

        HttpStatusException gone = assertThrows(HttpStatusException.class,
            () -> orders.update(Order.of("A-3", "x@example.com", Status.NEW, "1.00")));
        assertEquals(404, gone.status());
    }

    @Test
    void upsertInsertsThenUpdates(Orders orders) {
        UUID id = UUID.randomUUID();
        Order first = new Order(id, "U-1", "up@example.com", Status.NEW, new BigDecimal("5.00"), List.of(), null, 0, null, null);
        assertEquals(0, orders.upsert(first).version());
        Order second = orders.upsert(first.withTotal("6.00"));
        assertEquals(1, second.version());
        assertEquals(new BigDecimal("6.00"), orders.getById(id).total());
    }

    @Test
    void aDeclaredUniqueAnswers409NamingTheField(Orders orders) {
        orders.insert(Order.of("DUP", "a@example.com", Status.NEW, "1.00"));
        ValidationException conflict = assertThrows(ValidationException.class,
            () -> orders.insert(Order.of("DUP", "b@example.com", Status.NEW, "1.00")));
        assertEquals(409, conflict.status());
        assertEquals("Another order already has this reference.", conflict.getMessage());
        assertEquals(List.of(new Violation("reference", "is already taken")), conflict.violations());
        assertTrue(conflict.getCause() instanceof dev.blackmarlin.data.DataException, "the database error stays the cause");
    }

    @Test
    void anUndeclaredUniqueAnswers409NamingTheConstraint(Orders orders, Db db) {
        db.update("create unique index orders_email_once on orders (customer_email)");
        try {
            orders.insert(Order.of("E-1", "same@example.com", Status.NEW, "1.00"));
            HttpStatusException conflict = assertThrows(HttpStatusException.class,
                () -> orders.insert(Order.of("E-2", "same@example.com", Status.NEW, "1.00")));
            assertEquals(409, conflict.status());
            assertFalse(conflict instanceof ValidationException, conflict.toString());
            assertTrue(conflict.getMessage().contains("(orders_email_once)"), conflict.getMessage());
        } finally {
            db.update("drop index orders_email_once");
        }
    }

    @Test
    void arraysJsonAndEnumsRoundTrip(Orders orders) {
        Order order = new Order(null, "J-1", "j@example.com", Status.PAID, new BigDecimal("3.00"), List.of("gift", "rush"),
            new Order.Address("1 Main St", "Lagos"), 0, null, null);
        Order saved = orders.insert(order);
        Order read = orders.getById(saved.id());
        assertEquals(List.of("gift", "rush"), read.tags());
        assertEquals(new Order.Address("1 Main St", "Lagos"), read.shipTo());
        assertEquals(1, orders.countTagged("rush"));
        assertEquals(List.of(), orders.findByShipToIsNull());
    }

    @Test
    void derivedQueries(Orders orders) {
        seed(orders);
        assertEquals(2, orders.findByStatus(Status.PAID).size());
        assertEquals("C", orders.findByReference("C").orElseThrow().reference());
        assertEquals("D", orders.findFirstByCustomerEmailIgnoreCaseOrderByCreatedAtDesc("BOB@example.com").orElseThrow().reference());
        assertEquals(List.of("E", "D"), refs(orders.findTop2ByStatusInOrderByTotalDesc(List.of(Status.PAID, Status.SHIPPED))));
        assertEquals(List.of("A", "B"), refs(orders.findByCustomerEmailContaining("ada", Sort.by("reference"))));
        assertEquals(List.of(), orders.findByCustomerEmailContaining("%", Sort.unsorted()), "% is matched literally");
        assertEquals(2, orders.findByTotalBetween(new BigDecimal("20"), new BigDecimal("30")).size());
        assertEquals(List.of("A", "B", "E"), refs(orders.findByStatusOrTotalGreaterThanOrderByReference(Status.NEW,
            new BigDecimal("40"))));
        assertEquals(List.of(Status.NEW, Status.NEW), orders.findByCustomerEmail("ada@example.com").stream()
            .map(Orders.Summary::status).toList());
        assertEquals(2, orders.countByStatus(Status.PAID));
        assertTrue(orders.existsByReference("A"));
        assertFalse(orders.existsByReference("Z"));
        assertEquals(2, orders.deleteByStatusAndCreatedAtBefore(Status.NEW, Instant.now().plusSeconds(60)));
        assertEquals(3, orders.count());
    }

    @Test
    void queries(Orders orders) {
        List<Order> seeded = seed(orders);
        assertEquals(List.of("E", "C"), refs(orders.atLeast(Status.PAID, BigDecimal.ZERO)));
        assertEquals(List.of("E"), refs(orders.atLeast(Status.PAID, new BigDecimal("40"))));
        assertEquals(List.of(new Orders.StatusCount(Status.NEW, 2), new Orders.StatusCount(Status.PAID, 2),
            new Orders.StatusCount(Status.SHIPPED, 1)), orders.countsByStatus());
        assertEquals(new BigDecimal("75.00"), orders.totalFor(Status.PAID).orElseThrow());
        List<UUID> ids = seeded.stream().map(Order::id).toList();
        assertEquals(2, orders.ship(ids));
        assertEquals(3, orders.countByStatus(Status.SHIPPED));
    }

    @Test
    void pagesAndSorting(Orders orders) {
        seed(orders);
        Page<Order> first = orders.findAll(PageRequest.of(0, 2, Sort.by("total").descending()));
        assertEquals(List.of("E", "D"), refs(first.items()));
        assertEquals(5, first.total());
        assertEquals(3, first.totalPages());
        assertTrue(first.hasNext());
        Page<Order> last = orders.findAll(PageRequest.of(2, 2, Sort.by("total").descending()));
        assertEquals(List.of("A"), refs(last.items()));
        assertFalse(last.hasNext());

        Page<Order> paid = orders.findByStatus(Status.PAID, PageRequest.of(0, 1, Sort.by("reference")));
        assertEquals(List.of("C"), refs(paid.items()));
        assertEquals(2, paid.total());
        assertEquals(List.of("A", "B"), refs(orders.ofCustomer("ada@example.com", PageRequest.of(0, 10,
            Sort.by("reference"))).items()));

        HttpStatusException bad = assertThrows(HttpStatusException.class,
            () -> orders.findAll(Sort.by("password")));
        assertEquals(400, bad.status());
        assertTrue(bad.getMessage().contains("Can't sort Order by 'password'"), bad.getMessage());
    }

    @Test
    void insertAllBatchesAndKeepsOrder(Events events) {
        List<Event> many = IntStream.range(0, 12_000).mapToObj(i -> Event.named("e" + i, i % 10)).toList();
        List<Event> saved = events.insertAll(many);
        assertEquals(12_000, saved.size());
        assertEquals("e0", saved.getFirst().name());
        assertEquals("e11999", saved.getLast().name());
        assertTrue(saved.stream().allMatch(e -> e.id() != null && e.happenedAt() != null));
        assertEquals(12_000, events.count());
        assertEquals(6_000, events.countByWeightGreaterThanEqual(5));
        assertEquals(1 + 10 + 100 + 1000, events.findByNameStartingWith("e10").size(), "e10, e100-e109, e1000-e1099, e10000-e10999");
    }

    @Test
    void insertAllRejectsMixedIds(Events events) {
        List<Event> mixed = new ArrayList<>(List.of(Event.named("a", 1)));
        mixed.add(new Event(99L, "b", 1, null));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> events.insertAll(mixed));
        assertTrue(e.getMessage().contains("every Event with an id, or none"), e.getMessage());
        assertEquals(List.of(), events.insertAll(List.of()));
    }

    @Test
    void generatedIds(Events events) {
        Event saved = events.insert(Event.named("one", 1));
        assertTrue(saved.id() != null);
        assertEquals(saved, events.getById(saved.id()));
        Event chosen = events.insert(new Event(1_000_000L, "chosen", 2, null));
        assertEquals(1_000_000L, chosen.id());
    }

    private static List<Order> seed(Orders orders) {
        List<Order> out = new ArrayList<>();
        out.add(orders.insert(Order.of("A", "ada@example.com", Status.NEW, "10.00")));
        out.add(orders.insert(Order.of("B", "ada@example.com", Status.NEW, "20.00")));
        out.add(orders.insert(Order.of("C", "bob@example.com", Status.PAID, "30.00")));
        out.add(orders.insert(Order.of("D", "bob@example.com", Status.SHIPPED, "40.00")));
        out.add(orders.insert(Order.of("E", "cy@example.com", Status.PAID, "45.00")));
        return out;
    }

    private static List<String> refs(List<Order> orders) {
        return orders.stream().map(Order::reference).toList();
    }
}
