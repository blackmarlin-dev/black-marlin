package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.query.QueryLog;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.tests.data.app.Book;
import dev.blackmarlin.tests.data.app.Book_;
import dev.blackmarlin.tests.data.app.Books;
import dev.blackmarlin.tests.data.app.Chapter_;
import dev.blackmarlin.tests.data.app.Chapters;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Memo;
import dev.blackmarlin.tests.data.app.Memo_;
import dev.blackmarlin.tests.data.app.Memos;
import dev.blackmarlin.tests.data.app.Order;
import dev.blackmarlin.tests.data.app.Order.Status;
import dev.blackmarlin.tests.data.app.Order_;
import dev.blackmarlin.tests.data.app.Orders;
import dev.blackmarlin.testing.MarlinTest;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Row locks, update().set(), hardDelete(), subqueries and exists on Postgres (ADR 0085, phase 3). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class LocksUpdatesSubqueriesTest {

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
        db.update("insert into authors (id, name) values (?, 'Ada')", ada);
        db.update("insert into books (id, author_id, title) values (?, ?, 'Engines'), (?, ?, 'Notes'), (?, ?, 'Compilers')",
            engines, ada, notes, ada, compilers, ada);
        for (int i = 1; i <= 3; i++) {
            db.update("insert into chapters (id, book_id, number, title) values (?, ?, ?, ?)", UUID.randomUUID(), engines, i,
                "Engine " + i);
        }
        db.update("insert into chapters (id, book_id, number, title) values (?, ?, 1, 'Parsing')", UUID.randomUUID(), compilers);
    }

    private static List<String> titles(List<Book> rows) {
        return rows.stream().map(Book::title).sorted().toList();
    }

    @Test
    void aLockedSelectSkipsRowsAnotherTransactionHolds(Db db, Orders orders) {
        AtomicReference<List<String>> seen = new AtomicReference<>();
        QueryLog log = QueryLog.capture(() -> db.inTransaction(() -> {
            Order a = orders.select().where(Order_.reference.eq("A")).forUpdate().first().orElseThrow();
            Thread other = Thread.ofVirtual().start(() -> seen.set(db.inTransaction(() -> orders.select()
                .forUpdate()
                .skipLocked()
                .orderBy(Order_.reference.asc())
                .list()
                .stream().map(Order::reference).toList())));
            try {
                other.join();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return a;
        }));
        assertEquals(List.of("B", "C"), seen.get(), "the other transaction skips the row this one holds");
        assertEquals("select id, reference, customer_email, status, total, tags, ship_to, version, created_at, updated_at"
            + " from orders where reference = ? order by id limit ? for update", log.statements().getFirst().sql());
    }

    @Test
    void aLockWithJoinsLocksTheRootRowsOnly(Db db, Books books) {
        QueryLog log = QueryLog.capture(() -> assertEquals(List.of("Compilers", "Engines", "Notes"),
            titles(db.inTransaction(() -> books.select()
                .leftJoin(Book_.editor)
                .where(Book_.editor.name.isNull())
                .forNoKeyUpdate()
                .noWait()
                .list()))));
        assertTrue(log.statements().getFirst().sql().endsWith(" for no key update of books nowait"),
            log.statements().getFirst().sql());
    }

    @Test
    void locksFailWhereTheyCantHold(Orders orders) {
        assertEquals("forUpdate() locks rows until the transaction ends, but this select runs outside one, so the lock"
            + " would end with the statement. Run it in a @Transactional method or in db.inTransaction(...).",
            assertThrows(IllegalStateException.class, () -> orders.select().forUpdate().list()).getMessage());
        var counted = orders.select().forShare();
        assertEquals("count() can't lock rows: Postgres locks the rows a select returns. Remove forShare(), or lock the rows"
            + " with list() first.", assertThrows(IllegalStateException.class, counted::count).getMessage());
    }

    @Test
    void anUpdateSetsColumnsAndKeepsTheVersion(Orders orders) {
        Order before = orders.select().where(Order_.reference.eq("B")).first().orElseThrow();
        QueryLog log = QueryLog.capture(() -> assertEquals(2, orders.update()
            .set(Order_.status, Status.SHIPPED)
            .where(Order_.status.eq(Status.PAID))
            .execute()));
        assertEquals("update orders set status = ?, updated_at = now(), version = version + 1 where status = ?",
            log.statements().getFirst().sql());
        Order after = orders.select().where(Order_.reference.eq("B")).first().orElseThrow();
        assertEquals(Status.SHIPPED, after.status());
        assertEquals(before.version() + 1, after.version());
        assertTrue(!after.updatedAt().isBefore(before.updatedAt()));
        assertEquals(3, orders.update().set(Order_.customerEmail, "x@example.com").all().execute(), "all() changes every row");

        var everyRow = orders.update().set(Order_.status, Status.NEW);
        assertEquals("update() without where(...) would change every Order. Add a condition, or call all() to change every"
            + " row.", assertThrows(IllegalStateException.class, everyRow::execute).getMessage());
    }

    @Test
    void aPartialUpdateWritesOnlyItsColumnsAndCanCheckTheVersion(Orders orders) {
        Order read = orders.select().where(Order_.reference.eq("B")).first().orElseThrow();
        QueryLog log = QueryLog.capture(() -> assertEquals(1, orders.update()
            .set(Order_.customerEmail, "new@example.com")
            .where(Order_.id.eq(read.id()).and(Order_.version.eq(read.version())))
            .execute()));
        assertEquals("update orders set customer_email = ?, updated_at = now(), version = version + 1"
            + " where (id = ?) and (version = ?)", log.statements().getFirst().sql());
        Order after = orders.findById(read.id()).orElseThrow();
        assertEquals("new@example.com", after.customerEmail());
        assertEquals(read.status(), after.status(), "columns it doesn't set are left alone");

        assertEquals(0, orders.update()
            .set(Order_.customerEmail, "stale@example.com")
            .where(Order_.id.eq(read.id()).and(Order_.version.eq(read.version())))
            .execute(), "a writer holding the old version changes nothing");
        assertEquals("new@example.com", orders.findById(read.id()).orElseThrow().customerEmail());
    }

    @Test
    void anUpdateOfASoftDeletedEntityChangesLiveRowsAndHardDeleteRemoves(Db db, Memos memos) {
        UUID live = UUID.randomUUID();
        UUID gone = UUID.randomUUID();
        db.update("insert into memos (id, body, updated_by) values (?, 'live', 'ada'), (?, 'gone', 'ada')", live, gone);
        db.update("update memos set deleted_at = now() where id = ?", gone);
        QueryLog log = QueryLog.capture(() -> assertEquals(1, memos.update()
            .set(Memo_.body, "edited")
            .where(Memo_.body.startsWith("")).execute()));
        assertEquals("update memos set body = ?, updated_by = coalesce(?, updated_by) where (body like ?) and deleted_at is null",
            log.statements().getFirst().sql());
        assertEquals("ada", memos.findById(live).map(Memo::updatedBy).orElseThrow(), "no one signed in: updatedBy is kept");
        assertEquals(1, memos.select().withDeleted().where(Memo_.deletedAt.isNotNull()).hardDelete());
        assertEquals(List.of(live), db.query("select id from memos", row -> row.getObject(1, UUID.class)));
    }

    @Test
    void aSubqueryFiltersByAnotherTablesColumn(Books books, Chapters chapters) {
        QueryLog log = QueryLog.capture(() -> assertEquals(List.of("Compilers"), titles(books.select()
            .where(Book_.id.in(chapters.select(Chapter_.bookId).where(Chapter_.title.eq("Parsing"))))
            .list())));
        assertEquals("select id, author_id, editor_id, title from books where id in (select book_id from chapters where"
            + " title = ?) order by id", log.statements().getFirst().sql());
        assertEquals(List.of("Notes"), titles(books.select().where(Book_.id.notIn(chapters.select(Chapter_.bookId))).list()));
    }

    @Test
    void existsFindsRowsWithARelatedRow(Db db, Books books, Tenants tenants) throws Exception {
        QueryLog log = QueryLog.capture(() -> assertEquals(List.of("Engines"), titles(books.select()
            .where(Book_.chapters.exists(Chapter_.number.gt(2)))
            .list())));
        assertEquals("select id, author_id, editor_id, title from books where exists (select 1 from chapters \"chapters\""
            + " where \"chapters\".book_id = books.id and (\"chapters\".number > ?)) order by id",
            log.statements().getFirst().sql());
        assertEquals(List.of("Notes"), titles(books.select().where(Book_.chapters.notExists()).list()));

        db.update("insert into book_reviews (id, book_id, stars, deleted_at) values (?, ?, 5, now())", UUID.randomUUID(),
            engines);
        assertEquals(List.of(), titles(books.select().where(Book_.reviews.exists()).list()), "a deleted review doesn't count");

        db.update("insert into book_notes (id, tenant_id, book_id, text) values (?, 'acme', ?, 'ours'), (?, 'globex', ?,"
            + " 'theirs')", UUID.randomUUID(), engines, UUID.randomUUID(), compilers);
        assertEquals(List.of("Engines"), tenants.runAs("acme", () -> titles(books.select()
            .where(Book_.notes.exists()).list())), "only the current tenant's notes count");
    }

    @Test
    void existsTakesTheRelatedTablesOwnColumns(Books books) {
        var nested = books.select().where(Book_.chapters.exists(Chapter_.book.title.eq("Engines")));
        assertEquals("Book_.chapters.exists(...) takes a condition on the related table's own columns, not"
            + " Chapter_.book.title. Write that query with @Query.",
            assertThrows(IllegalStateException.class, nested::list).getMessage());
    }
}
