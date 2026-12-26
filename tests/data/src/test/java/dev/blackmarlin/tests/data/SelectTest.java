package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.Condition;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Slice;
import dev.blackmarlin.data.Sort;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Note;
import dev.blackmarlin.tests.data.app.Note_;
import dev.blackmarlin.tests.data.app.Notes;
import dev.blackmarlin.tests.data.app.Order;
import dev.blackmarlin.tests.data.app.Order.Status;
import dev.blackmarlin.tests.data.app.Order_;
import dev.blackmarlin.tests.data.app.Orders;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** The typed query builder and keyset pagination, on Postgres. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class SelectTest {

    @BeforeEach
    void empty(Db db) {
        db.update("delete from orders");
        db.update("delete from notes");
    }

    @Test
    void conditionsAndOrdering(Orders orders) {
        seed(orders);
        assertEquals(List.of("E", "C"), refs(orders.select()
            .where(Order_.status.eq(Status.PAID))
            .orderBy(Order_.total.desc())
            .list()));
        assertEquals(List.of("B", "C"), refs(orders.select()
            .where(Order_.total.between(new BigDecimal("20"), new BigDecimal("30")))
            .orderBy(Order_.reference.asc())
            .list()));
        assertEquals(List.of("A", "B", "E"), refs(orders.select()
            .where(Order_.status.eq(Status.NEW).or(Order_.total.gt(new BigDecimal("40"))))
            .orderBy(Order_.reference.asc())
            .list()));
        assertEquals(List.of("C", "D", "E"), refs(orders.select()
            .where(Order_.status.in(List.of(Status.NEW)).not())
            .orderBy(Order_.reference.asc())
            .list()));
        assertEquals(List.of("C", "D"), refs(orders.select()
            .where(Order_.customerEmail.eqIgnoreCase("BOB@example.com"))
            .orderBy(Order_.reference.asc())
            .list()));
        assertEquals(List.of(), orders.select().where(Order_.customerEmail.contains("%")).list(), "% is literal");
        assertEquals(List.of("A", "B"), refs(orders.select().where(Order_.customerEmail.startsWith("ada"))
            .orderBy(Order_.reference.asc()).list()));
        assertEquals(List.of("D"), refs(orders.select().orderBy(Order_.total.desc()).offset(1).limit(1).list()));
        assertEquals("A", orders.select().orderBy(Order_.total.asc()).first().orElseThrow().reference());
        assertEquals(2, orders.select().where(Order_.status.eq(Status.NEW)).count());
        assertTrue(orders.select().where(Order_.reference.eq("E")).exists());
        assertFalse(orders.select().where(Order_.reference.eq("Z")).exists());
        assertEquals(List.of(), orders.select().where(Order_.status.in(List.of())).list(), "in() of nothing matches nothing");
    }

    @Test
    void filtersBuiltStepByStep(Orders orders) {
        seed(orders);
        assertEquals(5, orders.select().where(filter(null, null)).count());
        assertEquals(2, orders.select().where(filter(Status.PAID, null)).count());
        assertEquals(1, orders.select().where(filter(Status.PAID, new BigDecimal("40"))).count());
    }

    private static Condition<Order> filter(Status status, BigDecimal min) {
        Condition<Order> where = Condition.always();
        if (status != null) {
            where = where.and(Order_.status.eq(status));
        }
        if (min != null) {
            where = where.and(Order_.total.ge(min));
        }
        return where;
    }

    @Test
    void pagesAndSortByName(Orders orders) {
        seed(orders);
        Page<Order> page = orders.select().where(Order_.status.ne(Status.SHIPPED))
            .page(PageRequest.of(1, 2, Sort.by("total").descending()));
        assertEquals(List.of("B", "A"), refs(page.items()));
        assertEquals(4, page.total());

        HttpStatusException bad = assertThrows(HttpStatusException.class, () -> orders.select().orderBy(Sort.by("secret")));
        assertEquals(400, bad.status());
        assertTrue(bad.getMessage().contains("Can't sort Order by 'secret'. Sort by one of: createdAt, customerEmail"),
            bad.getMessage());
    }

    @Test
    void nullsAndUnconditionalDeletesAreRefused(Orders orders) {
        NullPointerException npe = assertThrows(NullPointerException.class, () -> Order_.status.eq(null));
        assertTrue(npe.getMessage().contains("use status.isNull()"), npe.getMessage());
        IllegalStateException all = assertThrows(IllegalStateException.class, () -> orders.select().delete());
        assertTrue(all.getMessage().contains("would delete every Order"), all.getMessage());
        seed(orders);
        assertEquals(2, orders.select().where(Order_.status.eq(Status.NEW)).delete());
        assertEquals(3, orders.count());
    }

    @Test
    void keysetWalksEveryRowOnceInOrder(Orders orders) {
        List<Order> all = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            // Totals repeat, so the id has to break ties.
            all.add(orders.insert(Order.of("K" + i, "k@example.com", i % 3 == 0 ? Status.PAID : Status.NEW, (i % 7) + ".00")));
        }
        List<Order> expected = all.stream()
            .sorted(Comparator.comparing(Order::total).reversed().thenComparing(Order::id, Comparator.reverseOrder()))
            .toList();
        List<Order> walked = walk(cursor -> orders.select().orderBy(Order_.total.desc()).slice(10, cursor));
        assertEquals(refs(expected), refs(walked));

        // Mixed directions: status ascending, then total descending.
        List<Order> mixed = walk(cursor -> orders.select().orderBy(Order_.status.asc(), Order_.total.desc()).slice(7, cursor));
        assertEquals(refs(orders.select().orderBy(Order_.status.asc(), Order_.total.desc()).list()), refs(mixed));

        // With a condition, and rows added behind the cursor don't shift later slices.
        Slice<Order> first = orders.select().where(Order_.status.eq(Status.PAID)).orderBy(Order_.createdAt.asc()).slice(5, null);
        orders.insert(Order.of("EARLY", "k@example.com", Status.PAID, "1.00"));
        Slice<Order> second = orders.select().where(Order_.status.eq(Status.PAID)).orderBy(Order_.createdAt.asc())
            .slice(5, first.next());
        Set<String> seen = new HashSet<>(refs(first.items()));
        second.items().forEach(o -> assertTrue(seen.add(o.reference()), "no row twice"));
        assertEquals(5, second.items().size());
    }

    @Test
    void foreignOrBrokenCursorsAre400(Orders orders) {
        for (int i = 0; i < 3; i++) {
            orders.insert(Order.of("X" + i, "x@example.com", Status.NEW, i + ".00"));
        }
        String next = orders.select().orderBy(Order_.total.asc()).slice(1, null).next();
        HttpStatusException other = assertThrows(HttpStatusException.class,
            () -> orders.select().orderBy(Order_.createdAt.asc()).slice(1, next));
        assertEquals(400, other.status());
        assertTrue(other.getMessage().contains("belongs to a different query or order of Order"), other.getMessage());
        HttpStatusException broken = assertThrows(HttpStatusException.class,
            () -> orders.select().orderBy(Order_.total.asc()).slice(1, "not a cursor!"));
        assertEquals(400, broken.status());
        assertEquals(400, assertThrows(HttpStatusException.class, () -> orders.select().slice(0, null)).status());
    }

    @Test
    void aCursorKeepsItsFingerprintSoOldOnesStillWork(Orders orders) {
        for (int i = 0; i < 3; i++) {
            orders.insert(Order.of("F" + i, "f@example.com", Status.NEW, i + ".00"));
        }
        String next = orders.select().orderBy(Order_.total.desc()).slice(1, null).next();
        String text = new String(java.util.Base64.getUrlDecoder().decode(next), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(Integer.toHexString("orders:total desc,id desc".hashCode()), text.split("\u0000")[0]);
    }

    @Test
    void selectsAreTenantScoped(Notes notes, Tenants tenants) throws Exception {
        tenants.runAs("acme", () -> notes.insertAll(List.of(Note.titled("a1"), Note.titled("shared"))));
        tenants.runAs("globex", () -> notes.insertAll(List.of(Note.titled("g1"), Note.titled("shared"))));
        assertEquals(List.of("a1", "shared"), tenants.runAs("acme", () -> notes.select().orderBy(Note_.title.asc()).list())
            .stream().map(Note::title).toList());
        assertEquals(1L, tenants.runAs("globex", () -> notes.select()
            .where(Note_.title.eq("shared").or(Note_.title.eq("a1"))).count()), "an OR can't escape the tenant filter");
        assertEquals(1L, tenants.runAs("globex", () -> notes.select().where(Note_.title.eq("shared")).delete()));
        assertEquals(3L, tenants.acrossTenants("test", () -> notes.select().count()));
        assertEquals(List.of("a1", "g1", "shared"), tenants.acrossTenants("test",
            () -> walkNotes(cursor -> notes.select().orderBy(Note_.title.asc()).slice(2, cursor))));
    }

    private static List<Order> walk(Function<String, Slice<Order>> next) {
        List<Order> out = new ArrayList<>();
        String cursor = null;
        int slices = 0;
        do {
            Slice<Order> slice = next.apply(cursor);
            out.addAll(slice.items());
            cursor = slice.next();
            assertTrue(++slices < 100, "the walk ends");
        } while (cursor != null);
        return out;
    }

    private static List<String> walkNotes(Function<String, Slice<Note>> next) {
        List<String> out = new ArrayList<>();
        String cursor = null;
        do {
            Slice<Note> slice = next.apply(cursor);
            slice.items().forEach(n -> out.add(n.title()));
            cursor = slice.next();
        } while (cursor != null);
        return out;
    }

    private static void seed(Orders orders) {
        orders.insert(Order.of("A", "ada@example.com", Status.NEW, "10.00"));
        orders.insert(Order.of("B", "ada@example.com", Status.NEW, "20.00"));
        orders.insert(Order.of("C", "bob@example.com", Status.PAID, "30.00"));
        orders.insert(Order.of("D", "bob@example.com", Status.SHIPPED, "40.00"));
        orders.insert(Order.of("E", "cy@example.com", Status.PAID, "45.00"));
    }

    private static List<String> refs(List<Order> orders) {
        return orders.stream().map(Order::reference).toList();
    }
}
