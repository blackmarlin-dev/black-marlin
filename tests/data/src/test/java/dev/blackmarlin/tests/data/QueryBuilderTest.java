package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.query.QueryLog;
import dev.blackmarlin.data.Brackets;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.QueryBuilder;
import dev.blackmarlin.tests.data.app.Book;
import dev.blackmarlin.tests.data.app.Books;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Memo;
import dev.blackmarlin.tests.data.app.Memos;
import dev.blackmarlin.tests.data.app.Order;
import dev.blackmarlin.tests.data.app.Order.Status;
import dev.blackmarlin.tests.data.app.Order_;
import dev.blackmarlin.tests.data.app.Orders;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** createQueryBuilder(...), TypeORM's syntax, on Postgres (ADR 0086, phase 2). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class QueryBuilderTest {

    private final UUID ada = UUID.randomUUID();
    private final UUID engines = UUID.randomUUID();
    private final UUID notes = UUID.randomUUID();
    private final UUID compilers = UUID.randomUUID();

    @BeforeEach
    void seed(Db db, Orders orders) {
        db.update("delete from orders");
        db.update("delete from memos");
        db.update("delete from chapters");
        db.update("delete from covers");
        db.update("delete from book_notes");
        db.update("delete from book_reviews");
        db.update("delete from book_tags");
        db.update("delete from books");
        db.update("delete from authors");
        orders.insert(Order.of("A", "ada@example.com", Status.NEW, "10.00"));
        orders.insert(Order.of("B", "ada@example.com", Status.PAID, "20.00"));
        orders.insert(Order.of("C", "bob@example.com", Status.PAID, "30.00"));
        orders.insert(Order.of("D", "cy@example.com", Status.SHIPPED, "40.00"));
        db.update("insert into authors (id, name) values (?, 'Ada')", ada);
        db.update("insert into books (id, author_id, title) values (?, ?, 'Engines'), (?, ?, 'Notes'), (?, ?, 'Compilers')",
            engines, ada, notes, ada, compilers, ada);
        for (int i = 1; i <= 3; i++) {
            db.update("insert into chapters (id, book_id, number, title) values (?, ?, ?, ?)", UUID.randomUUID(), engines, i,
                "Engine " + i);
        }
        db.update("insert into chapters (id, book_id, number, title) values (?, ?, 1, 'Parsing')", UUID.randomUUID(), compilers);
    }

    private static List<String> references(List<Order> rows) {
        return rows.stream().map(Order::reference).toList();
    }

    @Test
    void whereOrderSkipAndTakeRunTheTypedQuery(Orders orders) {
        QueryLog log = QueryLog.capture(() -> assertEquals(List.of("C", "B"), references(orders.createQueryBuilder("order")
            .where("order.status = :status", Map.of("status", Status.PAID))
            .andWhere("order.total > :min", Map.of("min", new BigDecimal("5")))
            .orderBy("order.total", "DESC")
            .getMany())));
        QueryLog typed = QueryLog.capture(() -> orders.select()
            .where(Order_.status.eq(Status.PAID).and(Order_.total.gt(new BigDecimal("5"))))
            .orderBy(Order_.total.desc())
            .list());
        assertEquals(typed.statements().getFirst().sql(), log.statements().getFirst().sql(), "both builders write one query");

        assertEquals(List.of("B"), references(orders.createQueryBuilder("order")
            .orderBy("order.reference")
            .skip(1)
            .take(1)
            .getMany()));
        var page = orders.createQueryBuilder("order").orderBy("order.reference").take(2).getManyAndCount();
        assertEquals(List.of("A", "B"), references(page.items()));
        assertEquals(4, page.count());
        assertEquals(2, orders.createQueryBuilder("order").where("order.status = :s", Map.of("s", Status.PAID)).getCount());
        assertTrue(orders.createQueryBuilder("o").where("o.reference = :r", Map.of("r", "D")).getExists());
        assertEquals("D", orders.createQueryBuilder("o").where("o.reference = 'D'").getOneOrFail().reference());
        HttpStatusException none = assertThrows(HttpStatusException.class,
            () -> orders.createQueryBuilder("o").where("o.reference = 'Z'").getOneOrFail());
        assertEquals(404, none.status());
    }

    @Test
    void listsBracketsAndSetParameter(Orders orders) {
        assertEquals(List.of("A", "C"), references(orders.createQueryBuilder("order")
            .where("order.reference in (:...refs)", Map.of("refs", List.of("A", "C")))
            .orderBy("order.reference")
            .getMany()));
        assertEquals(List.of("A", "D"), references(orders.createQueryBuilder("order")
            .where("order.total >= :zero", Map.of("zero", BigDecimal.ZERO))
            .andWhere(new Brackets(qb -> qb
                .where("order.status = :new", Map.of("new", Status.NEW))
                .orWhere("lower(order.customerEmail) like :cy")))
            .setParameter("cy", "cy%")
            .orderBy("order.reference")
            .getMany()));
        assertEquals(List.of("B", "C"), references(orders.createQueryBuilder("order")
            .where("order.total between :low and :high and order.status <> :shipped")
            .setParameters(Map.of("low", new BigDecimal("15"), "high", new BigDecimal("35"), "shipped", Status.SHIPPED))
            .orderBy("order.reference")
            .getMany()));
    }

    @Test
    void joinsFilterAndAndSelectLoadsAShape(Books books) {
        List<Book> withEngines = books.createQueryBuilder("book")
            .innerJoin("book.chapters", "chapter")
            .where("chapter.title like :title", Map.of("title", "Engine%"))
            .getMany();
        assertEquals(List.of("Engines"), withEngines.stream().map(Book::title).toList(), "each book once");

        List<Books.Shelf> shelves = books.createQueryBuilder("book")
            .leftJoinAndSelect("book.chapters", "chapter")
            .where("book.title <> :notes", Map.of("notes", "Notes"))
            .orderBy("book.title")
            .getMany(Books.Shelf.class);
        assertEquals(List.of("Compilers", "Engines"), shelves.stream().map(s -> s.book().title()).toList());
        assertEquals(List.of(1, 3), shelves.stream().map(s -> s.chapters().size()).toList());

        var nowhere = books.createQueryBuilder("book").leftJoinAndSelect("book.chapters", "chapter");
        assertEquals("leftJoinAndSelect loads book.chapters, but getMany() returns Book, which has nowhere to put them."
            + " Name a record: getMany(BookWithChapters.class), with a component named chapters; or use leftJoin to"
            + " filter without loading.", assertThrows(IllegalStateException.class, nowhere::getMany).getMessage());
    }

    @Test
    void rawRowsAndGroupedRecords(Orders orders, Books books) {
        List<Map<String, Object>> totals = orders.createQueryBuilder("order")
            .select("order.status")
            .addSelect("SUM(order.total)", "total")
            .groupBy("order.status")
            .orderBy("total", "DESC")
            .getRawMany();
        assertEquals(List.of(Map.of("order_status", Status.PAID, "total", new BigDecimal("50.00")),
            Map.of("order_status", Status.SHIPPED, "total", new BigDecimal("40.00")),
            Map.of("order_status", Status.NEW, "total", new BigDecimal("10.00"))), totals);

        List<Orders.StatusCount> counts = orders.createQueryBuilder("order")
            .select("order.status")
            .addSelect("COUNT(order.id)", "orders")
            .groupBy("order.status")
            .having("COUNT(order.id) > :one", Map.of("one", 1))
            .getMany(Orders.StatusCount.class);
        assertEquals(List.of(new Orders.StatusCount(Status.PAID, 2)), counts);

        assertEquals(List.of(new Books.TitleChapters("Compilers", 1), new Books.TitleChapters("Engines", 3)),
            books.createQueryBuilder("book")
                .leftJoin("book.chapters", "chapter")
                .select("book.title")
                .addSelect("COUNT(chapter.id)", "chapters")
                .groupBy("book.title")
                .having("COUNT(chapter.id) > 0")
                .orderBy("book.title")
                .getMany(Books.TitleChapters.class));

        Map<String, Object> one = orders.createQueryBuilder("order").where("order.reference = 'A'").getRawOne().orElseThrow();
        assertEquals("A", one.get("order_reference"));
        assertEquals(Status.NEW, one.get("order_status"));
        assertEquals(List.of(new Orders.Buyer("ada@example.com"), new Orders.Buyer("bob@example.com")),
            orders.createQueryBuilder("order")
                .select("order.customerEmail")
                .distinct()
                .where("order.total < :max", Map.of("max", new BigDecimal("35")))
                .orderBy("order.customerEmail")
                .getMany(Orders.Buyer.class));
    }

    @Test
    void getSqlShowsTheQueryAndItsParameters(Orders orders) {
        QueryBuilder.Query query = orders.createQueryBuilder("order")
            .where("order.status in (:...statuses)", Map.of("statuses", List.of(Status.NEW, Status.PAID)))
            .orderBy("order.createdAt", "DESC")
            .take(5)
            .getQueryAndParameters();
        assertEquals("select id, reference, customer_email, status, total, tags, ship_to, version, created_at, updated_at"
            + " from orders where status in (?, ?) order by created_at desc, id desc limit ?", query.sql());
        assertEquals(List.of(Status.NEW, Status.PAID, 5), query.parameters());
        assertEquals("select status as \"order_status\", count(id) as \"n\" from orders group by status order by status",
            orders.createQueryBuilder("order").select("order.status").addSelect("count(order.id)", "n")
                .groupBy("order.status").getSql());
    }

    /**
     * The build fails these when a chain starts at createQueryBuilder (QueryBuilderChecksTest in
     * marlin-processor); each starts from a variable here, so the runtime checks are what's tested.
     */
    @Test
    void mistakesFailWithTheFixWhenTheyRun(Orders orders) {
        assertEquals("where(\"order.stauts = :s\"): order.stauts isn't a property of Order. Did you mean order.status?",
            message(() -> qb(orders).where("order.stauts = :s", Map.of("s", 1)).getMany()));
        assertEquals("where(\"order.status = :status\") uses :status, but it has no value. Pass Map.of(\"status\", ...) or"
            + " setParameter(\"status\", ...).",
            message(() -> qb(orders).where("order.status = :status").getMany()));
        BiFunction<QueryBuilder<Order>, String, QueryBuilder<Order>> where = QueryBuilder::where;
        assertEquals("where(\"order.reference = 'A'; drop table orders\") can't hold ; or a comment: it's one expression,"
            + " with values in parameters.",
            message(() -> where.apply(qb(orders), "order.reference = 'A'; drop table orders").getMany()));
        assertEquals("where(\"o.total > 1\") uses o, which isn't an alias here (order). Join it first, as in"
            + " leftJoin(\"order.<relation>\", \"o\").",
            message(() -> qb(orders).where("o.total > 1").getMany()));
        assertEquals("where(\"reference = :r\"): reference isn't alias.property. Write it with its alias, such as"
            + " order.reference (aliases: order).",
            message(() -> qb(orders).where("reference = :r", Map.of("r", "A")).getMany()));
        assertEquals("getMany() returns whole Order rows, but addSelect(\"order.reference\") picks values. Read them with"
            + " getRawMany(), or getMany(Record.class) with a record of them.",
            message(() -> qb(orders).select("order.reference").getMany()));
        assertEquals("addSelect(\"SUM(order.total)\") needs a name for its value: addSelect(\"SUM(order.total)\","
            + " \"total\").",
            message(() -> qb(orders).select("SUM(order.total)").getRawMany()));
        assertEquals("addSelect(\"order.reference\") reads order.reference, which isn't grouped or aggregated. Add"
            + " addGroupBy(\"order.reference\"), or aggregate it, as in MAX(order.reference).",
            message(() -> qb(orders).select("order.reference").addSelect("order.status")
                .groupBy("order.status").getRawMany()));
        assertEquals("innerJoin(\"order.customer\", \"c\"): Order has no relation customer. Relations come from foreign"
            + " keys to or from its table, and it has none.",
            message(() -> qb(orders).innerJoin("order.customer", "c")));
        assertEquals("setLock(\"pessimistic_write\") locks rows until the transaction ends, but this select runs outside"
            + " one, so the lock would end with the statement. Run it in a @Transactional method or in db.inTransaction(...).",
            message(() -> qb(orders).setLock("pessimistic_write").getMany()));
        var everyRow = qb(orders).update().set(Map.of("status", Status.NEW));
        assertEquals("update() without where(...) would change every Order. Add a condition; to change every row, use the"
            + " repository's update()...all().", message(everyRow::execute));
    }

    /** A builder in a variable, which the build leaves to the runtime checks. */
    private static QueryBuilder<Order> qb(Orders orders) {
        var qb = orders.createQueryBuilder("order");
        return qb;
    }

    @Test
    void locksRunInATransaction(Db db, Orders orders) {
        QueryLog log = QueryLog.capture(() -> db.inTransaction(() -> orders.createQueryBuilder("order")
            .where("order.status = :s", Map.of("s", Status.PAID))
            .setLock("pessimistic_write")
            .setOnLocked("skip_locked")
            .getMany()));
        assertTrue(log.statements().getFirst().sql().endsWith(" for update skip locked"), log.statements().getFirst().sql());
    }

    @Test
    void updatesAndDeletesNeedAWhere(Orders orders, Memos memos, Db db) {
        assertEquals(2, orders.createQueryBuilder("order")
            .update(Order.class)
            .set(Map.of("status", Status.SHIPPED))
            .where("status = :paid", Map.of("paid", Status.PAID))
            .execute());
        assertEquals(List.of("B", "C", "D"), references(orders.createQueryBuilder("order")
            .where("order.status = :s", Map.of("s", Status.SHIPPED)).orderBy("order.reference").getMany()));
        assertEquals(1, orders.createQueryBuilder("order").where("order.reference = 'B'").getOneOrFail().version(),
            "the @Version moves on");
        assertEquals(1, orders.createQueryBuilder("order").delete().from(Order.class).where("reference = :r",
            Map.of("r", "A")).execute());
        assertEquals(3, orders.count());

        UUID kept = UUID.randomUUID();
        UUID binned = UUID.randomUUID();
        db.update("insert into memos (id, body) values (?, 'kept'), (?, 'binned')", kept, binned);
        assertEquals(1, memos.createQueryBuilder("memo").softDelete().where("memo.body = :b", Map.of("b", "binned"))
            .execute());
        assertEquals(List.of("kept"), memos.createQueryBuilder("memo").getMany().stream().map(Memo::body).toList());
        assertEquals(1, memos.createQueryBuilder("memo").restore().where("id = :id", Map.of("id", binned)).execute());
        assertEquals(2, memos.createQueryBuilder("memo").getCount());
        assertEquals(1, memos.createQueryBuilder("memo").softDelete().where("id = :id", Map.of("id", binned)).execute());
        assertEquals(2, memos.createQueryBuilder("memo").delete().where("memo.body like :any", Map.of("any", "%"))
            .execute(), "delete() removes rows already marked deleted too");
        assertFalse(memos.createQueryBuilder("memo").withDeleted().getExists());
    }

    private static String message(Runnable query) {
        return assertThrows(RuntimeException.class, query::run).getMessage();
    }
}
