package dev.blackmarlin.tests.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.DataException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Tenants;
import dev.blackmarlin.core.query.QueryLog;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.tests.data.app.Author;
import dev.blackmarlin.tests.data.app.Book;
import dev.blackmarlin.tests.data.app.BookNote;
import dev.blackmarlin.tests.data.app.Book_;
import dev.blackmarlin.tests.data.app.Books;
import dev.blackmarlin.tests.data.app.Books.BookDetails;
import dev.blackmarlin.tests.data.app.Chapter;
import dev.blackmarlin.tests.data.app.DataTestModule;
import dev.blackmarlin.tests.data.app.Tag;
import dev.blackmarlin.testing.MarlinTest;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** Result shapes on Postgres: related rows loaded by key, one query per relation. */
@EnabledIf("dev.blackmarlin.tests.data.Docker#available")
@MarlinTest(DataTestModule.class)
class ResultShapesTest {

    private final UUID ada = UUID.randomUUID();
    private final UUID grace = UUID.randomUUID();
    private final UUID engines = UUID.randomUUID();
    private final UUID notes = UUID.randomUUID();
    private final UUID compilers = UUID.randomUUID();

    @BeforeEach
    void books(Db db) {
        db.update("delete from chapters");
        db.update("delete from covers");
        db.update("delete from book_notes");
        db.update("delete from book_tags");
        db.update("delete from tags");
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

    @Test
    void oneBookWithItsAuthorEditorAndChapters(Books books) {
        BookDetails details = books.findDetailsById(engines).orElseThrow();
        assertEquals("Engines", details.book().title());
        assertEquals(new Author(ada, "Ada"), details.author());
        assertEquals(new Author(grace, "Grace"), details.editor());
        assertEquals(3, details.chapters().size());
        assertTrue(details.chapters().stream().allMatch(c -> c.bookId().equals(engines)));
        List<UUID> ids = details.chapters().stream().map(Chapter::id).toList();
        // Postgres compares uuids as unsigned bytes, as their text sorts; UUID.compareTo is signed.
        assertEquals(ids.stream().sorted(Comparator.comparing(UUID::toString)).toList(), ids, "chapters come in id order");
        assertTrue(books.findDetailsById(UUID.randomUUID()).isEmpty());
    }

    @Test
    void manyToManyGoesThroughTheJoinTableInOneQuery(Books books, Db db) {
        UUID history = UUID.randomUUID();
        UUID science = UUID.randomUUID();
        db.update("insert into tags (id, label) values (?, 'history'), (?, 'science')", history, science);
        db.update("insert into book_tags (book_id, tag_id) values (?, ?), (?, ?), (?, ?)", engines, history, engines, science,
            compilers, science);

        Books.Tagged tagged = books.findTaggedById(engines).orElseThrow();
        assertEquals(List.of("history", "science"), tagged.tags().stream().map(Tag::label).sorted().toList());
        assertEquals(List.of(), books.findTaggedById(notes).orElseThrow().tags(), "no links, no tags");

        List<Book> rows = books.findAll();
        QueryLog joined = QueryLog.capture(() -> books.tagged(rows));
        assertEquals(1, joined.count(), "three books, one query through book_tags: " + joined.statements());
        List<Books.Tagged> all = books.tagged(rows);
        assertEquals(3, all.size());
        assertEquals(List.of("science"), all.stream().filter(t -> t.book().id().equals(compilers)).findFirst().orElseThrow()
            .tags().stream().map(Tag::label).toList());

        Books.TaggedShelf shelf = books.findTaggedShelfById(engines).orElseThrow();
        Books.TagUse sciences = shelf.tags().stream().filter(t -> t.tag().id().equals(science)).findFirst().orElseThrow();
        assertEquals(List.of("Compilers", "Engines"), sciences.books().stream().map(Book::title).sorted().toList());
    }

    @Test
    void missingRelationsAreNullOrEmpty(Books books) {
        BookDetails details = books.findDetailsById(notes).orElseThrow();
        assertNull(details.editor(), "editor_id is null");
        assertEquals(List.of(), details.chapters());
    }

    @Test
    void manyBooksShareTheRelationQueries(Books books) {
        List<BookDetails> adas = books.findByAuthorIdOrderByTitle(ada);
        assertEquals(List.of("Engines", "Notes"), adas.stream().map(d -> d.book().title()).toList());
        assertEquals(List.of(3, 0), adas.stream().map(d -> d.chapters().size()).toList());

        Page<BookDetails> page = books.findDetailsByAuthorId(ada, PageRequest.of(0, 1));
        assertEquals(2, page.total());
        assertEquals(1, page.items().size());

        List<BookDetails> titled = books.titled("%ers");
        assertEquals(List.of("Compilers"), titled.stream().map(d -> d.book().title()).toList());
        assertEquals("Ada", titled.getFirst().editor().name());
        assertEquals("Parsing", titled.getFirst().chapters().getFirst().title());
    }

    @Test
    void eachComponentIsOneQueryHoweverManyRows(Books books) {
        QueryLog one = QueryLog.capture(() -> books.findDetailsById(engines));
        assertEquals(4, one.count(), "the book, then author, editor and chapters: " + one.statements());
        QueryLog all = QueryLog.capture(() -> books.details(books.findAll()));
        assertEquals(4, all.count(), "three books cost the same: " + all.statements());
        assertEquals(java.util.Map.of("select id, name from authors where id = any(?) order by id", 2), all.repeated(),
            "author and editor both read authors, once each");
        QueryLog noEditor = QueryLog.capture(() -> books.findDetailsById(notes));
        assertEquals(3, noEditor.count(), "no editor ids, so no editor query: " + noEditor.statements());
        QueryLog page = QueryLog.capture(() -> books.findDetailsByAuthorId(ada, PageRequest.of(0, 10)));
        assertEquals(5, page.count(), "a page also counts its rows: " + page.statements());
    }

    @Test
    void aRouteOverItsQueryBudgetFailsInTests(TestClient client) {
        TestResponse loop = client.get("/books/authors-in-a-loop");
        assertEquals(500, loop.status(), loop.body());
        // The list, then per book: the book, its author, editor (when it has one) and chapters.
        assertTrue(loop.body().contains("GET /books/authors-in-a-loop ran 12 SQL statements, over its @QueryBudget(4). This"
            + " one ran 5 times: select id, name from authors where id = any(?)"), loop.body());
        assertTrue(loop.body().contains("A query per row is usually a loop"), loop.body());

        TestResponse shaped = client.get("/books/authors");
        assertEquals(200, shaped.status(), shaped.body());
        assertTrue(shaped.body().contains("\"Compilers\":\"Grace\""), shaped.body());

        TestResponse chapters = client.get("/books/" + engines + "/chapters");
        assertEquals(500, chapters.status(), "a route's own budget overrides the controller's");
        assertTrue(chapters.body().contains("over its @QueryBudget(1). Load less per request"), chapters.body());
    }

    @Test
    void rowsFromTheBuilderLoadThroughALoaderMethod(Books books) {
        List<Book> graces = books.select().where(Book_.authorId.eq(grace)).list();
        List<BookDetails> details = books.details(graces);
        assertEquals(List.of("Compilers"), details.stream().map(d -> d.book().title()).toList());
        assertEquals(List.of(), books.details(List.of()));
    }

    @Test
    void nestedShapesLoadEachLevel(Books books) {
        List<Books.Shelf> shelf = books.findShelfByAuthorId(ada).stream()
            .sorted(Comparator.comparing(s -> s.book().title())).toList();
        assertEquals(3, shelf.getFirst().chapters().size());
        assertTrue(shelf.getFirst().chapters().stream().allMatch(line -> line.book().id().equals(engines)));
    }

    @Test
    void twoRowsForOneComponentIsAnError(Books books, Db db) {
        db.update("insert into covers (id, book_id, url) values (?, ?, 'a.png'), (?, ?, 'b.png')", UUID.randomUUID(), engines,
            UUID.randomUUID(), engines);
        DataException e = assertThrows(DataException.class, () -> books.withCovers(books.findAll()));
        assertTrue(e.getMessage().contains("Two covers rows have book_id " + engines + ", but WithCover.cover holds one. Make it"
            + " a List, or add a unique index on covers (book_id)."), e.getMessage());
    }

    @Test
    void relatedRowsKeepTheirTenantFilter(Books books, Db db, Tenants tenants) throws Exception {
        db.update("insert into book_notes (id, tenant_id, book_id, text) values (?, 'acme', ?, 'ours'), (?, 'globex', ?,"
            + " 'theirs')", UUID.randomUUID(), engines, UUID.randomUUID(), engines);
        assertEquals(List.of("ours"), tenants.runAs("acme", () -> books.findAnnotatedById(engines)).orElseThrow().notes()
            .stream().map(BookNote::text).toList());
        assertEquals(2, tenants.acrossTenants("test", () -> books.findAnnotatedById(engines)).orElseThrow().notes().size());
    }
}
