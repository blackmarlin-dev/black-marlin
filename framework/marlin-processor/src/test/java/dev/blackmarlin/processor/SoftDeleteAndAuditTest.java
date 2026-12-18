package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** @DeletedAt, @CreatedBy and @UpdatedBy: the SQL they generate and the mistakes they catch. */
class SoftDeleteAndAuditTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Query;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String NOTE = """
        @Table("notes")
        public record Note(
            @Id UUID id,
            String body,
            Status status,
            @CreatedAt Instant createdAt,
            @CreatedBy UUID createdBy,
            @UpdatedBy UUID updatedBy,
            @DeletedAt Instant deletedAt) {

            public enum Status { DRAFT, PUBLISHED }
        }
        """;

    private static final String MODULE = """
        @Module(providers = Notes.class)
        public final class AppModule {
            @Provides
            static Db db(Config config) {
                return Db.builder().fromConfig(config, "db").build();
            }
        }
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** {@code Notes extends <parent>} with {@code body}, over {@code note}. */
    private static Compilation notes(String note, String parent, String body, String... extra) {
        String[] base = {"AppModule", MODULE, "Note", note,
            "Notes", "@Repository\npublic interface Notes extends " + parent + "<Note, UUID> {\n" + body + "\n}"};
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return compile(all);
    }

    @Nested
    class SoftDelete {

        private final Compilation compilation = notes(NOTE, "SoftDeleteRepository", """
            List<Note> findByStatus(Note.Status status);
            long deleteByStatus(Note.Status status);

            @Query("status = :status or body = :body")
            List<Note> matching(Note.Status status, String body);

            @Query("select * from notes where deleted_at is not null order by deleted_at desc")
            List<Note> trash();
            """);

        @Test
        void readsSkipDeletedRows() {
            compilation.assertSucceeded();
            String impl = compilation.generatedSource("shop.Notes_Impl");
            assertTrue(impl.contains("from notes where id = ? and deleted_at is null\""), impl);
            assertTrue(impl.contains("select count(*) from notes where deleted_at is null\""), impl);
            assertTrue(impl.contains("from notes where status = ? and deleted_at is null"), impl);
            assertTrue(impl.contains("where (status = ? or body = ?) and deleted_at is null"),
                "an OR in a condition can't escape the filter: " + impl);
            assertTrue(impl.contains("null, \"deleted_at\", shop.Note_.PROPERTIES"), "select() knows the column: " + impl);
            assertTrue(impl.contains("Reads skip rows whose deleted_at is set"), impl);
        }

        @Test
        void deletesMarkRowsInsteadOfRemovingThem() {
            String impl = compilation.generatedSource("shop.Notes_Impl");
            assertTrue(impl.contains("\"update notes set deleted_at = now() where id = ? and deleted_at is null\""), impl);
            assertTrue(impl.contains("\"update notes set deleted_at = now() where status = ? and deleted_at is null\""), impl);
            assertTrue(impl.contains("\"update notes set deleted_at = null where id = ? and deleted_at is not null\""), impl);
            assertTrue(impl.contains("public boolean purgeById(java.util.UUID id)"), impl);
            assertTrue(impl.contains("\"delete from notes where id = ?\""), "purge removes deleted rows too: " + impl);
        }

        @Test
        void updateLeavesTheDeletionAloneAndUpsertWritesIt() {
            String impl = compilation.generatedSource("shop.Notes_Impl");
            assertTrue(impl.contains("\"update notes set body = ?, status = ?, updated_by = ? where id = ? and deleted_at is null"
                + " returning"), impl);
            assertTrue(impl.contains("deleted_at = excluded.deleted_at returning"), "upserting a deleted id revives it: " + impl);
        }

        @Test
        void aFullQueryMayReadDeletedRowsWhenItSaysSo() {
            String impl = compilation.generatedSource("shop.Notes_Impl");
            assertTrue(impl.contains("\"select * from notes where deleted_at is not null order by deleted_at desc\""), impl);
        }
    }

    @Test
    void relatedRowsThatAreDeletedAreLeftOut() {
        Compilation compilation = notes(NOTE, "CrudRepository", """
            Optional<WithComments> findWithCommentsById(UUID id);

            record WithComments(Note note, @Via("note_id") List<Comment> comments) {
            }
            """, "Comment", """
            @Table("comments")
            public record Comment(@Id UUID id, UUID noteId, String text, @DeletedAt Instant deletedAt) {
            }
            """);
        compilation.assertSucceeded();
        String impl = compilation.generatedSource("shop.Notes_Impl");
        assertTrue(impl.contains("from comments where note_id = any(?) and deleted_at is null order by id\""), impl);
    }

    @Test
    void authorsComeFromThePrincipal() {
        Compilation compilation = notes(NOTE, "CrudRepository", "");
        compilation.assertSucceeded();
        String impl = compilation.generatedSource("shop.Notes_Impl");
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.actor(row.createdBy(), java.util.UUID::fromString,"
            + " \"Note.createdBy\")"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.actor(entity.updatedBy(), java.util.UUID::fromString,"
            + " \"Note.updatedBy\")"), impl);
        assertFalse(impl.contains("created_by = "), "update never changes who created the row: " + impl);
        assertTrue(impl.contains("updated_by = excluded.updated_by"), impl);
    }

    @Test
    void aStringAuthorTakesTheSubjectAsItIs() {
        Compilation compilation = notes(NOTE.replace("@CreatedBy UUID createdBy", "@CreatedBy String createdBy"),
            "CrudRepository", "");
        compilation.assertSucceeded();
        assertTrue(compilation.generatedSource("shop.Notes_Impl").contains("actor(row.createdBy(), subject -> subject,"));
    }

    @Test
    void aSoftDeleteRepositoryNeedsADeletedAtComponent() {
        notes(NOTE.replace("@DeletedAt Instant deletedAt", "Instant deletedAt"), "SoftDeleteRepository", "")
            .assertError("Notes extends SoftDeleteRepository, but Note has no @DeletedAt component.",
                "Add `@DeletedAt Instant deletedAt` to Note", "or extend CrudRepository.");
    }

    @Test
    void deletedAtIsATime() {
        notes(NOTE.replace("@DeletedAt Instant deletedAt", "@DeletedAt Boolean deletedAt"), "CrudRepository", "")
            .assertError("Note.deletedAt is @DeletedAt, so it must be an Instant or OffsetDateTime");
    }

    @Test
    void authorsMatchTheSubjectType() {
        notes(NOTE.replace("@UpdatedBy UUID updatedBy", "@UpdatedBy Integer updatedBy"), "CrudRepository", "")
            .assertError("Note.updatedBy is @UpdatedBy, so it must be a String, UUID or Long");
    }

    @Test
    void aColumnHasOneJob() {
        notes(NOTE.replace("@DeletedAt Instant deletedAt", "@DeletedAt @UpdatedAt Instant deletedAt"), "CrudRepository", "")
            .assertError("Note.deletedAt has 2 of @Id, @Version", "each column has one job. Keep one.");
    }

    @Test
    void aFullQueryMustSayWhetherItReadsDeletedRows() {
        notes(NOTE, "CrudRepository", """
            @Query("select * from notes where status = :status")
            List<Note> byStatus(Note.Status status);
            """)
            .assertError("@Query on byStatus reads notes without deleted_at, but Note has @DeletedAt, so it would return"
                + " deleted rows.", "Add deleted_at is null to the SQL, or deleted_at is not null to read only deleted ones.");
    }
}
