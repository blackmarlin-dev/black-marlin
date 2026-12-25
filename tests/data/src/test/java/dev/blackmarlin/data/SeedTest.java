package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.tests.data.app.Customer;
import dev.blackmarlin.tests.data.app.Customers;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Order;
import dev.blackmarlin.tests.data.app.Orders;
import dev.blackmarlin.tests.data.app.Ticket;
import dev.blackmarlin.tests.data.app.Tickets;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** {@code marlin seed} (ADR 0060) on a real Postgres: every table filled, keys valid, values readable. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(value = DataTestModule.class, properties = {"marlin.seed.count=4", "marlin.seed.seed=42"})
class SeedTest {

    private static final List<String> TABLES = List.of("orders", "events", "notes", "authors", "books", "chapters", "covers",
        "book_notes", "tags", "memos", "customers", "tickets");

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();

    @BeforeEach
    void empty(Db db) {
        db.update("truncate " + String.join(", ", TABLES) + ", book_tags cascade");
    }

    private int fill(Db db, Seed.Settings settings) {
        Map<String, Map<String, Seed.Described>> entities = Seed.entities(DataFeature.catalog(SeedTest.class.getClassLoader()));
        return new Seed(db, settings, new PrintStream(printed, true, StandardCharsets.UTF_8)).fill(entities);
    }

    private static Seed.Settings settings(long seed, Set<String> only) {
        return new Seed.Settings(4, seed, only, Set.of(), true, "default");
    }

    private static long count(Db db, String table) {
        return db.queryOne("select count(*) from " + table, r -> r.getLong(1)).orElseThrow();
    }

    @Test
    void theCommandRunsSeedersThenFillsEveryTable(MarlinApp app, Db db) throws Exception {
        assertEquals(0, Seed.run(app, SeedTest.class.getClassLoader()));

        for (String table : TABLES) {
            assertEquals(table.equals("tags") ? 5 : 4, count(db, table), table);
        }
        assertEquals(1, count(db, "tags where label = 'from-a-seeder'"), "the seeder ran too");
        assertTrue(count(db, "book_tags") > 0, "the many-to-many table between books and tags");
    }

    @Test
    void rowsReadBackThroughTheRepositories(Db db, Orders orders, Customers customers, Tickets tickets) {
        assertEquals(0, fill(db, settings(42, Set.of())), printed.toString(StandardCharsets.UTF_8));

        for (Order order : orders.findAll()) {
            assertNotNull(order.status());
            assertTrue(order.updatedAt().compareTo(order.createdAt()) >= 0, order.toString());
            assertEquals(0, order.version());
        }
        for (Customer customer : customers.findAll()) {
            // Encrypted as the repository would, and the blind index matches the same plain value.
            assertNotNull(customer.taxId());
            assertEquals(customer.id(), customers.findByTaxId(customer.taxId()).orElseThrow().id());
        }
        assertEquals(4, tickets.findAll().stream().map(Ticket::state).filter(s -> s != null).count());
        assertEquals(Set.of("default"), Set.copyOf(db.query("select tenant_id from notes", r -> r.getString(1))));
        assertEquals(Set.of("marlin-seed"), Set.copyOf(db.query("select created_by from memos", r -> r.getString(1))));
        assertEquals(0, count(db, "memos where deleted_at is not null"), "soft-deleted rows would be hidden");
    }

    @Test
    void theSameSeedMakesTheSameRows(Db db) {
        fill(db, settings(7, Set.of()));
        List<String> first = db.query("select reference || ' ' || customer_email || ' ' || total from orders order by 1", r -> r.getString(1));
        empty(db);
        fill(db, settings(7, Set.of()));
        assertEquals(first, db.query("select reference || ' ' || customer_email || ' ' || total from orders order by 1", r -> r.getString(1)));
        assertTrue(printed.toString(StandardCharsets.UTF_8).contains("--seed 7"), printed.toString(StandardCharsets.UTF_8));
    }

    @Test
    void seedingAgainAddsRowsAndChangesOnlyTheValuesThatClash(Db db) {
        fill(db, settings(7, Set.of()));
        // The same seed makes the same ids and references, which clash with the first run's rows.
        assertEquals(0, fill(db, settings(7, Set.of())), printed.toString(StandardCharsets.UTF_8));
        assertEquals(8, count(db, "orders"));
        assertEquals(8, count(db, "authors"));
        // Clashing values are made afresh; only after a few clashes does a unique column get a number added.
        assertEquals(0, count(db, "authors where name ~ '-[0-9]+$'"), "names aren't unique, so they never get a number");
    }

    @Test
    void aUniqueIndexOnAnExpressionMakesTheRowAgain(Db db) {
        db.update("create unique index authors_name_lower on authors (lower(name))");
        try {
            for (long seed = 1; seed <= 5; seed++) {
                assertEquals(0, fill(db, new Seed.Settings(20, seed, Set.of("authors"), Set.of(), true, "default")),
                    printed.toString(StandardCharsets.UTF_8));
            }
            assertEquals(100, count(db, "authors"));
        } finally {
            db.update("drop index authors_name_lower");
        }
    }

    @Test
    void onlyFillsTheNamedTablesAndPointsAtRowsAlreadyThere(Db db) {
        fill(db, settings(1, Set.of("books")));
        assertEquals(0, count(db, "books"));
        assertTrue(printed.toString(StandardCharsets.UTF_8).contains("a required foreign key has no rows to point at"),
            printed.toString(StandardCharsets.UTF_8));

        fill(db, settings(1, Set.of("authors")));
        fill(db, settings(2, Set.of("books")));
        assertEquals(4, count(db, "authors"));
        assertEquals(4, count(db, "books"));
        assertEquals(0, count(db, "chapters"));
        assertNull(db.queryOne("select id from books where author_id not in (select id from authors)", r -> r.getString(1))
            .orElse(null));
    }
}
