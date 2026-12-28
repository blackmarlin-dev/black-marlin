package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.query.QueryLog;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.tests.data.app.Author;
import dev.blackmarlin.tests.data.app.Book;
import dev.blackmarlin.tests.data.app.Book_;
import dev.blackmarlin.tests.data.app.Books;
import dev.blackmarlin.tests.data.app.Books.BookDetails;
import dev.blackmarlin.tests.data.app.DataTestModule;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** select() through relation paths on Postgres: joins, the rows they return once, and their filters (ADR 0085). */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class SelectJoinsTest {

    private final UUID ada = UUID.randomUUID();
    private final UUID grace = UUID.randomUUID();
    private final UUID engines = UUID.randomUUID();
    private final UUID notes = UUID.randomUUID();
    private final UUID compilers = UUID.randomUUID();

    private static final String BOOK_COLUMNS = "books.id, books.author_id, books.editor_id, books.title";

    @BeforeEach
    void books(Db db) {
        db.update("delete from chapters");
        db.update("delete from covers");
        db.update("delete from book_notes");
        db.update("delete from book_reviews");
        db.update("delete from book_tags");
        db.update("delete from books");
        db.update("delete from authors");
        db.update("insert into authors (id, name) values (?, 'Ada'), (?, 'Grace')", ada, grace);
        db.update("insert into books (id, author_id, editor_id, title) values (?, ?, ?, 'Engines'), (?, ?, null, 'Notes'),"
            + " (?, ?, ?, 'Compilers')", engines, ada, grace, notes, ada, compilers, grace, ada);
        for (int i = 1; i <= 3; i++) {
            db.update("insert into chapters (id, book_id, number, title) values (?, ?, ?, ?)", UUID.randomUUID(), engines, i,
                "Engine " + i);
        }
        db.update("insert into chapters (id, book_id, number, title) values (?, ?, 1, 'Parsing')", UUID.randomUUID(), compilers);
    }

    private static List<String> titles(List<Book> rows) {
        return rows.stream().map(Book::title).toList();
    }

    @Test
    void aToOneJoinFiltersAndOrdersByTheRelatedRow(Books books) {
        QueryLog log = QueryLog.capture(() -> assertEquals(List.of("Engines", "Notes"), titles(books.select()
            .join(Book_.author)
            .where(Book_.author.name.eq("Ada"))
            .orderBy(Book_.title.asc())
            .list())));
        assertEquals("select " + BOOK_COLUMNS + " from books join authors \"author\" on \"author\".id = books.author_id"
            + " where \"author\".name = ? order by books.title, books.id", log.statements().getFirst().sql());

        assertEquals(List.of("Compilers", "Engines", "Notes"), titles(books.select()
            .join(Book_.author)
            .orderBy(Book_.author.name.desc(), Book_.title.asc())
            .list()), "Grace's book, then Ada's");
        assertEquals(List.of("Engines"), titles(books.select()
            .join(Book_.author)
            .where(Book_.author.name.eq("Ada").and(Book_.title.startsWith("E")))
            .list()), "conditions on both tables combine");
    }

    @Test
    void twoRelationsToOneTableAreTwoPaths(Books books) {
        assertEquals(List.of("Compilers"), titles(books.select()
            .join(Book_.author)
            .join(Book_.editor)
            .where(Book_.author.name.eq("Grace").and(Book_.editor.name.eq("Ada")))
            .list()));
    }

    @Test
    void aLeftJoinKeepsRowsWithoutARelatedRow(Books books) {
        assertEquals(List.of("Engines", "Notes"), titles(books.select()
            .leftJoin(Book_.editor)
            .where(Book_.editor.name.isNull().or(Book_.editor.name.eq("Grace")))
            .orderBy(Book_.title.asc())
            .list()));
        assertEquals(List.of("Compilers", "Engines"), titles(books.select()
            .join(Book_.editor)
            .orderBy(Book_.title.asc())
            .list()), "an inner join leaves out the book without an editor");
    }

    @Test
    void aToManyJoinReturnsEachRootRowOnce(Books books) {
        QueryLog log = QueryLog.capture(() -> assertEquals(List.of("Compilers", "Engines"), titles(books.select()
            .join(Book_.chapters)
            .where(Book_.chapters.number.ge(1))
            .orderBy(Book_.title.asc())
            .list())));
        assertEquals("select books.id, books.author_id, books.editor_id, books.title from books where books.id in"
            + " (select books.id from books join chapters \"chapters\" on \"chapters\".book_id = books.id where"
            + " \"chapters\".number >= ?) order by books.title, books.id", log.statements().getFirst().sql());

        var page = books.select().join(Book_.chapters).where(Book_.chapters.title.startsWith("Engine"))
            .page(PageRequest.of(0, 10));
        assertEquals(List.of("Engines"), titles(page.items()));
        assertEquals(1, page.total(), "three matching chapters, one book");
        assertEquals(1, books.select().join(Book_.chapters).where(Book_.chapters.title.startsWith("Engine")).count());
        assertTrue(books.select().join(Book_.chapters).where(Book_.chapters.title.eq("Parsing")).exists());
        assertFalse(books.select().join(Book_.chapters).where(Book_.chapters.title.eq("Nothing")).exists());
    }

    @Test
    void countExistsAndDeleteFilterThroughTheJoins(Books books, Db db) {
        assertEquals(2, books.select().join(Book_.author).where(Book_.author.name.eq("Ada")).count());
        assertTrue(books.select().join(Book_.editor).where(Book_.editor.name.eq("Ada")).exists());
        // Notes has no chapters, so nothing references it.
        assertEquals(1, books.select().join(Book_.author)
            .where(Book_.author.name.eq("Ada").and(Book_.title.eq("Notes")))
            .delete());
        assertEquals(List.of("Compilers", "Engines"), titles(books.select().orderBy(Book_.title.asc()).list()));
    }

    @Test
    void aJoinedTableKeepsItsTenantFilter(Books books, Db db, Tenants tenants) throws Exception {
        db.update("insert into book_notes (id, tenant_id, book_id, text) values (?, 'acme', ?, 'ours'), (?, 'globex', ?,"
            + " 'theirs')", UUID.randomUUID(), engines, UUID.randomUUID(), engines);
        assertEquals(List.of(), tenants.runAs("acme", () -> titles(books.select()
            .join(Book_.notes)
            .where(Book_.notes.text.eq("theirs"))
            .list())), "acme can't find books by globex's notes");
        assertEquals(List.of("Engines"), tenants.runAs("globex", () -> titles(books.select()
            .join(Book_.notes)
            .where(Book_.notes.text.eq("theirs"))
            .list())));
        assertEquals(List.of("Engines"), tenants.acrossTenants("test", () -> titles(books.select()
            .join(Book_.notes)
            .where(Book_.notes.text.eq("theirs"))
            .list())), "across tenants, every note counts");
    }

    @Test
    void aJoinedTableSkipsItsDeletedRows(Books books, Db db) {
        db.update("insert into book_reviews (id, book_id, stars, deleted_at) values (?, ?, 5, null), (?, ?, 1, now())",
            UUID.randomUUID(), engines, UUID.randomUUID(), notes);
        assertEquals(List.of("Engines"), titles(books.select()
            .join(Book_.reviews)
            .orderBy(Book_.title.asc())
            .list()), "Notes' only review is deleted");
        assertEquals(List.of("Compilers", "Engines", "Notes"), titles(books.select()
            .leftJoin(Book_.reviews)
            .orderBy(Book_.title.asc())
            .list()), "a left join keeps every book");
    }

    @Test
    void intoLoadsTheResultShapeForTheRows(Books books) {
        QueryLog log = QueryLog.capture(() -> {
            List<BookDetails> details = books.select()
                .join(Book_.author)
                .where(Book_.author.name.eq("Ada"))
                .orderBy(Book_.title.asc())
                .into(BookDetails.class)
                .list();
            assertEquals(List.of("Engines", "Notes"), details.stream().map(d -> d.book().title()).toList());
            assertEquals(new Author(ada, "Ada"), details.getFirst().author());
            assertEquals(3, details.getFirst().chapters().size());
        });
        assertEquals(4, log.count(), "the books, then authors, editors and chapters: " + log.statements());

        IllegalArgumentException wrong = assertThrows(IllegalArgumentException.class, () -> books.select().into(String.class).list());
        assertTrue(wrong.getMessage().startsWith("String isn't a result shape of Books. Load one of: "), wrong.getMessage());
    }

    @Test
    void mistakesNameTheFix(Books books) {
        // Written in one chain, this fails the build (QueryChecks); through a variable, the runtime says the same.
        var select = books.select();
        IllegalStateException unjoined = assertThrows(IllegalStateException.class,
            () -> select.where(Book_.author.name.eq("Ada")).list());
        assertEquals("Book_.author.name needs .join(Book_.author) or .leftJoin(Book_.author) on this select.",
            unjoined.getMessage());
        IllegalStateException many = assertThrows(IllegalStateException.class,
            () -> books.select().join(Book_.chapters).orderBy(Book_.chapters.title.asc()).list());
        assertEquals("Can't order Book by Book_.chapters.title: one Book has many. Order by Book's columns, or by a to-one"
            + " relation's.", many.getMessage());
        IllegalStateException slice = assertThrows(IllegalStateException.class,
            () -> books.select().join(Book_.author).orderBy(Book_.author.name.asc()).slice(10, null));
        assertEquals("slice() pages by Book's own columns, but this select orders by Book_.author.name. Order by Book's"
            + " columns, or use page().", slice.getMessage());
        IllegalStateException twice = assertThrows(IllegalStateException.class,
            () -> books.select().join(Book_.author).leftJoin(Book_.author));
        assertEquals("Book_.author is joined twice on this select. Join it once.", twice.getMessage());
    }
}
