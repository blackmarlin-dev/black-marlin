package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.blackmarlin.core.query.QueryLog;
import dev.blackmarlin.data.Condition;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.tests.data.app.Book_;
import dev.blackmarlin.tests.data.app.Books;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Order;
import dev.blackmarlin.tests.data.app.Order.Status;
import dev.blackmarlin.tests.data.app.Order_;
import dev.blackmarlin.tests.data.app.Orders;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** select(Record.class), aggregates, groupBy, having and distinct on Postgres (ADR 0085, phase 2). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class ProjectionsTest {

    @BeforeEach
    void seed(Db db, Orders orders) {
        db.update("delete from orders");
        orders.insert(Order.of("A", "ada@example.com", Status.NEW, "10.00"));
        orders.insert(Order.of("B", "ada@example.com", Status.NEW, "20.00"));
        orders.insert(Order.of("C", "bob@example.com", Status.PAID, "30.00"));
        orders.insert(Order.of("D", "bob@example.com", Status.SHIPPED, "40.00"));
        orders.insert(Order.of("E", "cy@example.com", Status.PAID, "45.00"));
    }

    @Test
    void aRecordReadsTheColumnsOfItsComponentsNames(Orders orders) {
        QueryLog log = QueryLog.capture(() -> {
            List<Orders.Summary> paid = orders.select(Orders.Summary.class)
                .where(Order_.status.eq(Status.PAID))
                .orderBy(Order_.total.desc())
                .list();
            assertEquals(List.of(new BigDecimal("45.00"), new BigDecimal("30.00")),
                paid.stream().map(Orders.Summary::total).toList());
            assertEquals(Status.PAID, paid.getFirst().status());
        });
        assertEquals("select id, status, total from orders where status = ? order by total desc, id desc",
            log.statements().getFirst().sql());
    }

    @Test
    void groupsAndTotals(Orders orders) {
        QueryLog log = QueryLog.capture(() -> assertEquals(
            List.of(new Orders.StatusCount(Status.NEW, 2), new Orders.StatusCount(Status.PAID, 2)),
            orders.select(Orders.StatusCount.class)
                .columns(Order_.status, Order_.id.count())
                .groupBy(Order_.status)
                .having(Order_.id.count().gt(1L))
                .orderBy(Order_.status.asc())
                .list()));
        assertEquals("select status, count(id) as orders from orders group by status having count(id) > ? order by status",
            log.statements().getFirst().sql());
        assertEquals(List.of(new Orders.StatusCount(Status.PAID, 2), new Orders.StatusCount(Status.SHIPPED, 1),
                new Orders.StatusCount(Status.NEW, 2)),
            orders.select(Orders.StatusCount.class)
                .columns(Order_.status, Order_.id.count())
                .groupBy(Order_.status)
                .orderBy(Order_.total.sum().desc())
                .list(), "ordered by an aggregate, then by the group");
    }

    @Test
    void aggregateReadsOneValue(Orders orders) {
        assertEquals(Optional.of(new BigDecimal("75.00")),
            orders.select().where(Order_.status.eq(Status.PAID)).aggregate(Order_.total.sum()));
        assertEquals(Optional.of(new BigDecimal("45.00")), orders.select().aggregate(Order_.total.max()));
        assertEquals(Optional.of(Status.SHIPPED), orders.select().aggregate(Order_.status.max()));
        assertEquals(0, new BigDecimal("29").compareTo(orders.select().aggregate(Order_.total.avg()).orElseThrow()));
        assertEquals(Optional.of(3L), orders.select().aggregate(Order_.customerEmail.countDistinct()));
        assertEquals(Optional.empty(), orders.select().where(Order_.reference.eq("none")).aggregate(Order_.total.sum()),
            "a sum over no rows is null");
        assertEquals(Optional.of(0L), orders.select().where(Order_.reference.eq("none")).aggregate(Order_.id.count()));
    }

    @Test
    void distinctOrdersByItsColumnsAndPages(Orders orders) {
        QueryLog log = QueryLog.capture(() -> {
            Page<Orders.Buyer> page = orders.select(Orders.Buyer.class).distinct().page(PageRequest.of(0, 2));
            assertEquals(List.of(new Orders.Buyer("ada@example.com"), new Orders.Buyer("bob@example.com")), page.items());
            assertEquals(3, page.total());
        });
        assertEquals("select distinct customer_email from orders order by customer_email limit ?",
            log.statements().getFirst().sql());
        assertEquals("select count(*) from (select distinct customer_email from orders) counted",
            log.statements().get(1).sql());
    }

    @Test
    void aToManyJoinItReadsGivesARowPerRelatedRow(Db db, Books books) {
        UUID ada = UUID.randomUUID();
        UUID engines = UUID.randomUUID();
        UUID notes = UUID.randomUUID();
        db.update("delete from chapters");
        db.update("delete from covers");
        db.update("delete from book_notes");
        db.update("delete from book_reviews");
        db.update("delete from book_tags");
        db.update("delete from books");
        db.update("delete from authors");
        db.update("insert into authors (id, name) values (?, 'Ada')", ada);
        db.update("insert into books (id, author_id, title) values (?, ?, 'Engines'), (?, ?, 'Notes')", engines, ada, notes, ada);
        for (int i = 1; i <= 3; i++) {
            db.update("insert into chapters (id, book_id, number, title) values (?, ?, ?, ?)", UUID.randomUUID(), engines, i,
                "Engine " + i);
        }
        QueryLog log = QueryLog.capture(() -> assertEquals(
            List.of(new Books.TitleChapters("Engines", 3), new Books.TitleChapters("Notes", 0)),
            books.select(Books.TitleChapters.class)
                .columns(Book_.title, Book_.chapters.id.count())
                .leftJoin(Book_.chapters)
                .groupBy(Book_.title)
                .orderBy(Book_.title.asc())
                .list()));
        assertEquals("select books.title as title, count(\"chapters\".id) as chapters from books left join chapters"
            + " \"chapters\" on \"chapters\".book_id = books.id group by books.title order by books.title",
            log.statements().getFirst().sql());
        assertEquals(List.of(new Books.Title("Engines")), books.select(Books.Title.class)
            .join(Book_.chapters)
            .where(Book_.chapters.title.startsWith("Engine"))
            .list(), "a join used only to filter returns each book once");
    }

    @Test
    void mistakesTheBuildCantSeeFailWhenTheQueryRuns(Orders orders, Books books) {
        var unnamed = orders.select(Orders.StatusCount.class);
        assertEquals("StatusCount.orders isn't a component of Order. Rename it after one of Order's components, or give"
            + " each component's value with columns(...).", assertThrows(IllegalStateException.class, unnamed::list).getMessage());

        var ungrouped = orders.select(Orders.Summary.class);
        ungrouped.columns(Order_.id, Order_.status, Order_.total.sum()).groupBy(Order_.status);
        assertEquals("Summary.id isn't grouped or aggregated. Add its column to groupBy(...), or aggregate it, such as with"
            + " max().", assertThrows(IllegalStateException.class, ungrouped::list).getMessage());

        var counted = orders.select(Orders.Summary.class);
        assertEquals("columns(...) gives 2 values, but Summary has 3 components (id, status, total). Give one per component,"
            + " in order.", assertThrows(IllegalArgumentException.class,
                () -> counted.columns(Order_.id, Order_.status)).getMessage());

        Condition<Order> big = Order_.total.sum().gt(BigDecimal.TEN);
        assertEquals("where(...) can't compare total.sum(): where filters rows before they're grouped. Compare it in"
            + " having(...), on a select(Record.class) with groupBy(...).",
            assertThrows(IllegalStateException.class, () -> orders.select().where(big)).getMessage());

        assertEquals("Address isn't declared in Orders. Declare the record in Orders, so Black Marlin writes its row mapper.",
            assertThrows(IllegalArgumentException.class, () -> orders.select(Order.Address.class)).getMessage());

        var distinct = orders.select(Orders.Buyer.class).distinct();
        distinct.orderBy(Order_.total.desc());
        assertEquals("Can't order by total: a distinct select orders by its columns. Order by one of Buyer's, or remove"
            + " distinct().", assertThrows(IllegalStateException.class, distinct::list).getMessage());

        var fanOut = books.select(Books.TitleChapters.class);
        fanOut.columns(Book_.title, Book_.chapters.id.count()).leftJoin(Book_.chapters).leftJoin(Book_.reviews)
            .groupBy(Book_.title);
        assertEquals("This select reads Book_.chapters and also joins Book_.reviews: each Book_.chapters row would repeat"
            + " once per Book_.reviews row, and totals would count it again. Run them as two selects.",
            assertThrows(IllegalStateException.class, fanOut::list).getMessage());
    }
}
