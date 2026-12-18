package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Result shapes: records built around an entity, with related rows loaded by foreign key. */
class ResultShapesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Query;
        import java.util.*;
        """;

    private static final String AUTHOR = """
        @Table("authors")
        public record Author(@Id UUID id, String name) {
        }
        """;

    private static final String BOOK = """
        @Table("books")
        public record Book(@Id UUID id, UUID authorId, UUID editorId, String title) {
        }
        """;

    private static final String CHAPTER = """
        @Table("chapters")
        public record Chapter(@Id UUID id, UUID bookId, int number, String title) {
        }
        """;

    private static final String COVER = """
        @Table("covers")
        public record Cover(@Id UUID id, UUID bookId, String url) {
        }
        """;

    private static final String MIGRATION = "create table books (id uuid primary key);\n";

    // ------------------------------------------------------------------ the snapshot

    private static String column(String name, String type, boolean nullable) {
        return """
            {"name": "%s", "type": "%s", "enum": false, "nullable": %s, "default": null, "identity": false, "generated": false}"""
            .formatted(name, type, nullable);
    }

    private static String fk(String column, String table, String references) {
        return """
            {"name": "%s_fkey", "columns": ["%s"], "table": "public.%s", "references": ["%s"]}"""
            .formatted(column, column, table, references);
    }

    private static String table(String name, List<String> columns, List<String> unique, List<String> foreignKeys) {
        return """
            {"schema": "public", "name": "%s", "columns": [%s], "primaryKey": ["id"], "unique": [%s], "foreignKeys": [%s]}"""
            .formatted(name, String.join(", ", columns), String.join(", ", unique.stream().map(u -> "[\"" + u + "\"]").toList()),
                String.join(", ", foreignKeys));
    }

    private static final String AUTHORS = table("authors", List.of(column("id", "uuid", false), column("name", "text", false)),
        List.of(), List.of());
    private static final String CHAPTERS = table("chapters", List.of(column("id", "uuid", false),
        column("book_id", "uuid", false), column("number", "integer", false), column("title", "text", false)),
        List.of(), List.of(fk("book_id", "books", "id")));

    private static String books(String... foreignKeys) {
        return table("books", List.of(column("id", "uuid", false), column("author_id", "uuid", false),
            column("editor_id", "uuid", true), column("title", "text", false)), List.of(), List.of(foreignKeys));
    }

    private static String covers(boolean unique) {
        return table("covers", List.of(column("id", "uuid", false), column("book_id", "uuid", false), column("url", "text", false)),
            unique ? List.of("book_id") : List.of(), List.of(fk("book_id", "books", "id")));
    }

    /** Build options for a snapshot holding {@code tables}, with a migration it matches. */
    private static List<String> snapshot(String... tables) {
        try {
            Path root = Files.createTempDirectory("marlin-shapes-test");
            Path migrations = Files.createDirectories(root.resolve("src/main/resources/db/migration"));
            Files.writeString(migrations.resolve("V1__books.sql"), MIGRATION);
            Path schema = Files.createDirectories(root.resolve("db")).resolve("schema.json");
            Files.writeString(schema, """
                {"version": 1, "postgres": "17.2", "migrations": [{"file": "V1__books.sql", "sha256": "%s"}],
                 "enums": {}, "tables": [%s], "queries": []}
                """.formatted(sha256(MIGRATION), String.join(", ", tables)));
            return List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Compilation compile(List<String> options, String books, String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Author", IMPORTS + AUTHOR);
        sources.put("shop.Book", IMPORTS + BOOK);
        sources.put("shop.Chapter", IMPORTS + CHAPTER);
        sources.put("shop.Cover", IMPORTS + COVER);
        sources.put("shop.Books", IMPORTS + """
            @Repository
            public interface Books extends CrudRepository<Book, UUID> {
            %s
            }
            """.formatted(books));
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources, options);
    }

    private static final String DETAILS = """
        public record BookDetails(Book book, Author author, List<Chapter> chapters) {
        }
        """;

    private static final String DETAILS_VIA = """
        public record BookDetails(Book book, @Via("author_id") Author author, @Via("book_id") List<Chapter> chapters) {
        }
        """;

    private static final String FIND_DETAILS = "    Optional<BookDetails> findDetailsById(UUID id);";

    // ------------------------------------------------------------------ loading

    @Test
    void viaLoadsEachRelationWithOneQuery() {
        Compilation c = compile(List.of(), """
                Optional<BookDetails> findDetailsById(UUID id);
                List<BookDetails> findByTitleStartingWith(String prefix);
                Page<BookDetails> findByAuthorId(UUID authorId, PageRequest page);
                @Query("title = :title")
                List<BookDetails> titled(String title);
                @Query("select * from books where title like :pattern")
                List<BookDetails> matching(String pattern);
                List<BookDetails> details(List<Book> books);
                BookDetails details(Book book);
            """, "BookDetails", DETAILS_VIA);
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Books_Impl");
        assertTrue(impl.contains("\"select id, name from authors where id = any(?) order by id\""), impl);
        assertTrue(impl.contains("\"select id, book_id, number, title from chapters where book_id = any(?) order by id\""), impl);
        assertTrue(impl.contains("// author: books.author_id = authors.id"), impl);
        assertTrue(impl.contains("// chapters: chapters.book_id = books.id"), impl);
        assertTrue(impl.contains("BookDetails for each Book: 2 more queries, however many rows."), impl);
        assertTrue(impl.contains("return loadBookDetails(books);"), impl);
        assertTrue(impl.contains("return loadBookDetails(java.util.List.of(book)).getFirst();"), impl);
        assertTrue(impl.contains(".map(row -> loadBookDetails(java.util.List.of(row)).getFirst())"), impl);
        assertTrue(impl.contains("java.util.List<shop.BookDetails> items = loadBookDetails(db.query("), impl);
        assertFalse(impl.contains("UnsupportedOperationException"), impl);
        assertTrue(impl.indexOf("private java.util.List<shop.BookDetails> loadBookDetails(") == impl.lastIndexOf(
            "private java.util.List<shop.BookDetails> loadBookDetails("), "one loader, however many methods use it");
    }

    @Test
    void foreignKeysInTheSnapshotNeedNoVia() {
        Compilation c = compile(snapshot(AUTHORS, books(fk("author_id", "authors", "id")), CHAPTERS, covers(true)),
            FIND_DETAILS + "\n    Optional<WithCover> findWithCoverById(UUID id);", "BookDetails", DETAILS, "WithCover", """
                public record WithCover(Book book, Cover cover) {
                }
                """);
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Books_Impl");
        assertTrue(impl.contains("// author: books.author_id = authors.id"), impl);
        assertTrue(impl.contains("// cover: covers.book_id = books.id"), impl);
        assertTrue(impl.contains("coverBy = dev.blackmarlin.data.Repositories.byKey(coverRows,\n            shop.Cover::bookId, null)"),
            "a unique column needs no runtime check");
    }

    @Test
    void nestedShapesLoadOneLevelAtATime() {
        Compilation c = compile(List.of(), "    List<Shelf> findShelfByAuthorId(UUID authorId);", "Shelf", """
                public record Shelf(Book book, @Via("book_id") List<ChapterView> chapters) {
                }
                """, "ChapterView", """
                public record ChapterView(Chapter chapter, @Via("book_id") Book book) {
                }
                """);
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Books_Impl");
        assertTrue(impl.contains("loadChapterView(db.query("), impl);
        assertTrue(impl.contains("x -> x.chapter().bookId()"), impl);
        assertTrue(impl.contains("Books_Impl::map, "), "the book is read with the entity's own mapper");
    }

    @Test
    void aRelatedTenantScopedEntityIsFilteredByTenant() {
        Compilation c = compile(List.of(), FIND_DETAILS, "BookDetails", """
                public record BookDetails(Book book, @Via("book_id") List<Note> notes) {
                }
                """, "Note", """
                @Table("book_notes")
                public record Note(@Id UUID id, @TenantId UUID tenantId, UUID bookId, String text) {
                }
                """);
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Books_Impl");
        assertTrue(impl.contains("\"select id, tenant_id, book_id, text from book_notes where book_id = any(?) and tenant_id = ?"
            + " order by id\""), impl);
        assertTrue(impl.contains("tenant == null ? null : java.util.UUID.fromString(tenant)"), impl);
        assertTrue(impl.contains("public Books_Impl(dev.blackmarlin.data.Db db, dev.blackmarlin.data.Tenants tenants)"), impl);
    }

    @Test
    void aSyncBuildWithoutTheSnapshotStillCompiles() throws IOException {
        Path queries = Files.createTempDirectory("marlin-shapes-sync").resolve("queries.json");
        Compilation c = compile(List.of("-Amarlin.sync=" + queries), FIND_DETAILS, "BookDetails", DETAILS);
        c.assertSucceeded();
        assertTrue(c.generatedSource("shop.Books_Impl").contains("Compiled by marlin to read the queries or draft a migration."));
    }

    @Test
    void aDraftAddsTheForeignKeysAShapeFollows() throws IOException {
        Path file = Files.createTempDirectory("marlin-shapes-draft").resolve("draft.sql");
        List<String> options = new ArrayList<>(snapshot(AUTHORS, books()));
        options.add("-Amarlin.draft=" + file);
        compile(options, FIND_DETAILS, "BookDetails", DETAILS).assertSucceeded();
        String sql = Files.readString(file);
        assertTrue(sql.contains("create table chapters ("), sql);
        assertTrue(sql.endsWith("""
            -- BookDetails.author follows books.author_id.
            alter table books add foreign key (author_id) references authors (id);

            -- BookDetails.chapters follows chapters.book_id.
            alter table chapters add foreign key (book_id) references books (id);
            create index on chapters (book_id);
            """), sql);
    }

    // ------------------------------------------------------------------ what fails the build

    @Test
    void withoutTheSnapshotAComponentNeedsVia() {
        compile(List.of(), FIND_DETAILS, "BookDetails", DETAILS).assertError(
            "BookDetails.author needs @Via(\"author_id\") naming the column that links books and authors: this build has no"
                + " db/schema.json to find the foreign key in. Run `marlin db sync`");
    }

    @Test
    void twoForeignKeysBetweenTheTablesNeedVia() {
        compile(snapshot(AUTHORS, books(fk("author_id", "authors", "id"), fk("editor_id", "authors", "id")), CHAPTERS,
            covers(true)), FIND_DETAILS, "BookDetails", DETAILS).assertError(
            "BookDetails.author could follow books.author_id or books.editor_id. Say which with @Via(\"author_id\").");
    }

    @Test
    void tablesWithoutAForeignKeyNeedOne() {
        compile(snapshot(AUTHORS, books(), CHAPTERS, covers(true)), FIND_DETAILS, "BookDetails", DETAILS).assertError(
            "BookDetails.author needs a foreign key between books and authors on their ids, and db/schema.json has none. Add one"
                + " in a new migration and run `marlin db sync`, or name the column with @Via(\"author_id\").");
    }

    @Test
    void oneRelatedRowNeedsAUniqueColumn() {
        compile(snapshot(AUTHORS, books(fk("author_id", "authors", "id")), CHAPTERS, covers(false)),
            "    Optional<WithCover> findWithCoverById(UUID id);", "WithCover", """
                public record WithCover(Book book, Cover cover) {
                }
                """).assertError("WithCover.cover holds one Cover, but covers.book_id isn't unique, so a Book can have several."
            + " Make it a List<Cover>, or add a unique index on covers (book_id) in a new migration.");
    }

    @Test
    void theForeignKeyColumnNeedsAComponent() {
        Map<String, String> noAuthorId = Map.of("shop.Book", IMPORTS + """
            @Table("books")
            public record Book(@Id UUID id, UUID editorId, String title) {
            }
            """);
        Compilation c = Compilation.compile(new LinkedHashMap<>(Map.of(
            "shop.Author", IMPORTS + AUTHOR, "shop.Chapter", IMPORTS + CHAPTER, "shop.Book", noAuthorId.get("shop.Book"),
            "shop.Books", IMPORTS + "@Repository public interface Books extends CrudRepository<Book, UUID> {\n" + FIND_DETAILS
                + "\n}", "shop.BookDetails", IMPORTS + DETAILS)),
            snapshot(AUTHORS, table("books", List.of(column("id", "uuid", false), column("author_id", "uuid", true),
                column("editor_id", "uuid", true), column("title", "text", false)), List.of(),
                List.of(fk("author_id", "authors", "id"))), CHAPTERS));
        c.assertError("BookDetails.author follows books.author_id, which Book has no component for. Add `UUID authorId` to Book.");
    }

    @Test
    void keysOfDifferentTypesCantBeMatched() {
        compile(List.of(), FIND_DETAILS, "BookDetails", """
                public record BookDetails(Book book, @Via("book_id") List<Section> pages) {
                }
                """, "Section", """
                @Table("sections")
                public record Section(@Id UUID id, Long bookId) {
                }
                """).assertError("BookDetails.pages matches Book.id (UUID) with Section.bookId (Long). Give them the same type.");
    }

    @Test
    void viaNamesAColumnOneOfTheEntitiesHas() {
        compile(List.of(), FIND_DETAILS, "BookDetails", """
                public record BookDetails(Book book, @Via("writer_id") Author author) {
                }
                """).assertError("BookDetails.author is @Via(\"writer_id\"), but neither Book nor Author has a component for"
            + " column writer_id. Name a mapped column, or add a component for it.");
    }

    @Test
    void aShapeStartsWithTheRepositorysEntity() {
        compile(List.of(), "    List<AuthorView> findViewByTitle(String title);", "AuthorView", """
                public record AuthorView(Author author, @Via("author_id") List<Book> books) {
                }
                """).assertError("findViewByTitle returns AuthorView, which is built around Author (its first component), but"
            + " Books stores Book. Start AuthorView with the Book, or load it from the repository of Author.");
    }

    @Test
    void otherValuesInAShapeNeedAQuery() {
        compile(List.of(), FIND_DETAILS, "BookDetails", """
                public record BookDetails(Book book, long chapterCount) {
                }
                """).assertError("BookDetails.chapterCount is a long. After its entity, a result shape holds related @Table"
            + " records", "Read other values with a @Query.");
    }

    @Test
    void aShapeCantHoldItself() {
        compile(List.of(), "    Optional<Series> findSeriesById(UUID id);", "Series", """
                public record Series(Book book, @Via("editor_id") Series next) {
                }
                """).assertError("Series holds itself (through Series), so loading it would never end. Give each level its own"
            + " record");
    }

    @Test
    void aMethodTakingTheEntityLoadsAShape() {
        compile(List.of(), "    List<Book> again(List<Book> books);").assertError(
            "again takes a List of Book rows, so it loads a result shape for them. Return List<BookDetails(Book book, ...)>");
    }

    @Test
    void aBrokenShapeIsReportedOnce() {
        Compilation c = compile(List.of(), FIND_DETAILS + "\n    List<BookDetails> findByTitle(String title);",
            "BookDetails", DETAILS);
        assertTrue(c.errors().stream().filter(e -> e.contains("BookDetails.author needs @Via")).count() == 1, c.errors().toString());
    }

    @Test
    void namesStillParseWithASubjectWord() {
        List<String> errors = new ArrayList<>(compile(List.of(), """
                List<Book> findAllByTitle(String title);
                List<Book> findBooksByTitle(String title);
                long countByAuthorId(UUID authorId);
            """).errors());
        assertTrue(errors.isEmpty(), errors.toString());
    }
}
