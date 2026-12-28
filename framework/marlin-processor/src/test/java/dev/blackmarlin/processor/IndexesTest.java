package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

/** @Index, @Unique and many-to-many through @Via(table = ...) (ADR 0041). */
class IndexesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String USER = """
        @Table("users")
        %s
        public record User(@Id UUID id, %s String email, UUID teamId, UUID tenantId, String handle, List<String> tags,
                           Instant createdAt) {
        }
        """;

    private static final String USERS = """
        @Repository
        public interface Users extends CrudRepository<User, UUID> {
        }
        """;

    private static final String MIGRATION = "create table users (id uuid primary key);\n";

    private static final List<String> USER_COLUMNS = List.of(
        column("id", "uuid", false), column("email", "text", false), column("team_id", "uuid", true),
        column("tenant_id", "uuid", true), column("handle", "text", true), column("tags", "text[]", true),
        column("created_at", "timestamp with time zone", true));

    /** The user record with {@code onRecord} above it and {@code onEmail} on its email. */
    private static String user(String onRecord, String onEmail) {
        return USER.formatted(onRecord, onEmail);
    }

    private static Compilation compile(String user, List<String> options, String... extraNamesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.User", IMPORTS + user);
        sources.put("shop.Users", IMPORTS + USERS);
        for (int i = 0; i < extraNamesAndCode.length; i += 2) {
            sources.put("shop." + extraNamesAndCode[i], IMPORTS + extraNamesAndCode[i + 1]);
        }
        return Compilation.compile(sources, options);
    }

    private static Compilation compile(String user) {
        return compile(user, List.of());
    }

    // ------------------------------------------------------------------ the snapshot

    private static String column(String name, String type, boolean nullable) {
        return """
            {"name": "%s", "type": "%s", "enum": false, "nullable": %s, "default": null, "identity": false, "generated": false}"""
            .formatted(name, type, nullable);
    }

    private static String index(String name, List<String> columns, boolean unique, String method, String where) {
        List<String> quoted = columns.stream().map(c -> "\"" + c.replace(" desc", "") + "\"").toList();
        List<String> desc = columns.stream().map(c -> String.valueOf(c.endsWith(" desc"))).toList();
        return """
            {"name": "%s", "columns": [%s], "descending": [%s], "unique": %s, "method": "%s", "where": %s}"""
            .formatted(name, String.join(", ", quoted), String.join(", ", desc), unique, method,
                where == null ? "null" : "\"" + where + "\"");
    }

    /** The users table; {@code indexes} null leaves the key out, as an older marlin db sync did. */
    private static String usersTable(List<String> indexes, String... foreignKeys) {
        return table("users", USER_COLUMNS, indexes, foreignKeys);
    }

    private static String table(String name, List<String> columns, List<String> indexes, String... foreignKeys) {
        return """
            {"schema": "public", "name": "%s", "columns": [%s], "primaryKey": ["id"], "unique": [], "foreignKeys": [%s]%s}"""
            .formatted(name, String.join(", ", columns), String.join(", ", foreignKeys),
                indexes == null ? "" : ", \"indexes\": [" + String.join(", ", indexes) + "]");
    }

    private static String fk(String column, String table, String references) {
        return """
            {"name": "%s_fkey", "columns": ["%s"], "table": "public.%s", "references": ["%s"]}"""
            .formatted(column, column, table, references);
    }

    private static List<String> snapshot(String... tables) {
        try {
            Path root = Files.createTempDirectory("marlin-index-test");
            Path migrations = Files.createDirectories(root.resolve("db/migration"));
            Files.writeString(migrations.resolve("V1__users.sql"), MIGRATION);
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(MIGRATION.getBytes(StandardCharsets.UTF_8)));
            Path schema = root.resolve("schema.json");
            Files.writeString(schema, """
                {"version": 1, "postgres": "17.2", "migrations": [{"file": "V1__users.sql", "sha256": "%s"}],
                 "enums": {}, "tables": [%s], "queries": []}
                """.formatted(sha, String.join(", ", tables)));
            return List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations);
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ declaring them

    @Test
    void declaredIndexesCompileAndUniquesAreNamedForTheConflict() {
        Compilation c = compile(user("@Index({\"tenantId\", \"createdAt desc\"}) @Index(value = \"tags\", using = Index.Using.GIN)"
            + " @Unique({\"tenantId\", \"handle\"})", "@Unique"));
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Users_Impl");
        assertTrue(impl.contains("java.util.Map.entry(\"users_email_key\", java.util.List.of(\"email\"))"), impl);
        assertTrue(impl.contains("java.util.Map.entry(\"users_tenant_id_handle_key\", java.util.List.of(\"tenantId\", \"handle\"))"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.translate(e, \"User\", UNIQUE);"), impl);
    }

    @Test
    void aUniqueMessageIsWhatADuplicateAnswers() {
        Compilation c = compile(user("@Unique(value = {\"tenantId\", \"handle\"}, message = \"That handle is taken in your team.\")",
            "@Unique"));
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Users_Impl");
        assertTrue(impl.contains("private static final java.util.Map<String, String> CONFLICTS = java.util.Map.ofEntries(\n"
            + "        java.util.Map.entry(\"users_tenant_id_handle_key\", \"That handle is taken in your team.\"));"), impl);
        assertFalse(impl.contains("users_email_key\", \""), "email keeps the default wording: " + impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.translate(e, \"User\", UNIQUE, CONFLICTS);"), impl);
    }

    @Test
    void withoutUniquesTheConflictStaysGeneric() {
        String impl = compile(user("@Index(\"teamId\")", "")).generatedSource("shop.Users_Impl");
        assertFalse(impl.contains("UNIQUE"), impl);
    }

    @Test
    void onAComponentItTakesNoNames() {
        compile(user("", "@Index(\"email\")"))
            .assertError("@Index on User.email covers that component, so it takes no names", "move the @Index to the record");
    }

    @Test
    void onTheRecordItNeedsComponents() {
        compile(user("@Unique", ""))
            .assertError("@Unique on User needs the components it covers, such as @Unique({\"tenantId\", \"email\"})");
    }

    @Test
    void anEntryIsAComponentAndAnOrder() {
        compile(user("@Index(\"createdAt down\")", ""))
            .assertError("@Index on User has \"createdAt down\". Write a component name, optionally followed by asc or desc");
    }

    @Test
    void anUnknownComponentSuggestsTheClosest() {
        compile(user("@Index(\"tenantid\")", ""))
            .assertError("@Index on User names tenantid, which User has no component for (did you mean tenantId?)",
                "Use the record's component names");
    }

    @Test
    void aComponentOnlyOnce() {
        compile(user("@Index({\"email\", \"email desc\"})", ""))
            .assertError("@Index on User names email twice. Name each component once.");
    }

    @Test
    void hashCoversOneColumn() {
        compile(user("@Index(value = {\"email\", \"handle\"}, using = Index.Using.HASH)", ""))
            .assertError("@Index on User uses HASH, which covers one column, but it names 2", "BTREE");
    }

    @Test
    void uniqueNeedsBtree() {
        compile(user("@Index(value = \"tags\", unique = true, using = Index.Using.GIN)", ""))
            .assertError("@Index on User is unique and uses GIN, but Postgres makes unique indexes only with BTREE");
    }

    @Test
    void onlyBtreeKeepsAnOrder() {
        compile(user("@Index(value = \"createdAt desc\", using = Index.Using.BRIN)", ""))
            .assertError("@Index on User sorts createdAt desc, but only BTREE indexes keep an order");
    }

    @Test
    void aNameIsLowerCase() {
        compile(user("", "@Unique(name = \"Users-Email\")"))
            .assertError("@Unique on User.email is named \"Users-Email\", which Postgres would fold or reject");
    }

    @Test
    void aDefaultNameLongerThanPostgresKeepsNeedsOne() {
        String user = """
            @Table("users")
            @Index({"aVeryLongComponentNameForTheIndex", "anotherVeryLongComponentName"})
            public record User(@Id UUID id, String aVeryLongComponentNameForTheIndex, String anotherVeryLongComponentName) {
            }
            """;
        compile(user).assertError("longer than Postgres's 63 characters, so Postgres would shorten it. Name it:");
    }

    @Test
    void twoIndexesCantShareAName() {
        compile(user("@Index(value = \"handle\", name = \"users_lookup\")", "@Index(name = \"users_lookup\")"))
            .assertError("User declares two indexes named users_lookup. Give one of them another name");
    }

    @Test
    void anEncryptedComponentCantBeIndexed() {
        compile(user("", "@Encrypt @Unique"))
            .assertError("@Unique on User.email covers User.email, which is @Encrypt", "@Encrypt(searchable = true)");
    }

    @Test
    void aUniqueOnASoftDeleteEntityWarnsWithoutWhere() {
        String user = """
            @Table("users")
            public record User(@Id UUID id, @Unique String email, @Unique(where = "deleted_at is null") String handle,
                               @DeletedAt Instant deletedAt) {
            }
            """;
        Compilation c = compile(user);
        c.assertSucceeded();
        c.assertWarning("@Unique on User.email also counts deleted rows, so a deleted User keeps its email taken."
            + " Add where = \"deleted_at is null\"");
        assertFalse(c.warnings().stream().anyMatch(w -> w.contains("User.handle")), c.warnings().toString());
    }

    // ------------------------------------------------------------------ against the snapshot

    @Test
    void aSnapshotWithoutIndexesSaysSoOnce() {
        Compilation c = compile(user("@Index(\"teamId\")", "@Unique"), snapshot(usersTable(null)));
        c.assertSucceeded();
        c.assertWarning("db/schema.json was written before marlin db sync recorded indexes", "Run `marlin db sync` again");
    }

    @Test
    void aMissingIndexFailsTheBuild() {
        compile(user("@Index({\"tenantId\", \"createdAt desc\"})", ""), snapshot(usersTable(List.of())))
            .assertError("users needs the index (tenant_id, created_at desc) for @Index on User.",
                "Run `marlin g migration` to draft it, or remove the @Index.");
    }

    @Test
    void theSameIndexUnderAnotherNameCounts() {
        Compilation c = compile(user("", "@Unique"), snapshot(usersTable(List.of(
            index("users_email_unique", List.of("email"), true, "btree", null)))));
        c.assertSucceeded();
        assertTrue(c.generatedSource("shop.Users_Impl").contains("java.util.Map.entry(\"users_email_unique\""));
    }

    @Test
    void aPredicateComparesAsPostgresPrintsIt() {
        compile(user("", "@Unique(where = \"deleted_at is null\")"), snapshot(usersTable(List.of(
            index("users_email_key", List.of("email"), true, "btree", "(deleted_at IS NULL)"))))).assertSucceeded();
    }

    @Test
    void anIndexDeclaredDifferentlyFails() {
        compile(user("", "@Unique(where = \"deleted_at is null\")"), snapshot(usersTable(List.of(
            index("users_email_key", List.of("email"), true, "btree", null)))))
            .assertError("users has an index named users_email_key, but it's unique (email), and @Unique on User.email"
                + " declares unique (email) where deleted_at is null.", "Run `marlin g migration` to draft the change");
    }

    @Test
    void methodAndOrderCount() {
        compile(user("@Index(value = \"tags\", using = Index.Using.GIN)", ""), snapshot(usersTable(List.of(
            index("users_tags_idx", List.of("tags"), false, "btree", null)))))
            .assertError("users has an index named users_tags_idx, but it's (tags), and @Index on User declares using gin (tags).");
        compile(user("@Index(\"createdAt desc\")", ""), snapshot(usersTable(List.of(
            index("users_created_at_idx", List.of("created_at desc"), false, "btree", null))))).assertSucceeded();
    }

    @Test
    void aDraftCreatesTheMissingIndexesAndListsTheUndeclaredOnes() throws IOException {
        Path file = Files.createTempDirectory("marlin-index-draft").resolve("draft.sql");
        List<String> options = new ArrayList<>(snapshot(usersTable(List.of(
            index("users_email_key", List.of("email"), true, "btree", null),
            index("users_handle_idx", List.of("handle"), false, "btree", null)))));
        options.add("-Amarlin.draft=" + file);
        compile(user("@Index(value = \"tags\", using = Index.Using.GIN)", "@Unique(where = \"deleted_at is null\")"), options)
            .assertSucceeded();
        String sql = Files.readString(file);
        assertTrue(sql.contains("-- @Index on User. On a large table, use `create index concurrently` in a migration of its own.\n"
            + "create index users_tags_idx on users using gin (tags);"), sql);
        assertTrue(sql.contains("drop index users_email_key;\n"
            + "create unique index users_email_key on users (email) where deleted_at is null;"), sql);
        assertEquals("users: users_handle_idx (handle)\n", Files.readString(Path.of(file + ".undeclared")));
    }

    // ------------------------------------------------------------------ relations

    private static final String PROFILE = """
        @Table("profiles")
        public record Profile(@Id UUID id, %s UUID userId, String bio) {
        }
        """;

    private static final String WITH_PROFILE = """
        public record UserWithProfile(User user, @Via("user_id") Profile profile) {
        }
        """;

    private static final String USERS_WITH_PROFILE = """
        @Repository
        public interface Users extends CrudRepository<User, UUID> {
            List<UserWithProfile> withProfiles(List<User> users);
        }
        """;

    private static Compilation withProfile(String onUserId) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.User", IMPORTS + user("", ""));
        sources.put("shop.Users", IMPORTS + USERS_WITH_PROFILE);
        sources.put("shop.Profile", IMPORTS + PROFILE.formatted(onUserId));
        sources.put("shop.UserWithProfile", IMPORTS + WITH_PROFILE);
        return Compilation.compile(sources);
    }

    @Test
    void aDeclaredUniqueSettlesAOneRowRelation() {
        String guarded = withProfile("").generatedSource("shop.Users_Impl");
        assertTrue(guarded.contains("Two profiles rows have user_id"), guarded);
        String settled = withProfile("@Unique").generatedSource("shop.Users_Impl");
        assertFalse(settled.contains("Two profiles rows have user_id"), settled);
    }

    private static final String TAG = """
        @Table("tags")
        public record Tag(@Id UUID id, String label) {
        }
        """;

    private static final String USERS_WITH_TAGS = """
        @Repository
        public interface Users extends CrudRepository<User, UUID> {
            Optional<UserTags> findTagsById(UUID id);
        }
        """;

    private static Compilation withTags(String via, List<String> options) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.User", IMPORTS + user("", ""));
        sources.put("shop.Users", IMPORTS + USERS_WITH_TAGS);
        sources.put("shop.Tag", IMPORTS + TAG);
        sources.put("shop.UserTags", IMPORTS + "public record UserTags(User user, " + via + ") {\n}\n");
        return Compilation.compile(sources, options);
    }

    @Test
    void manyToManyLoadsThroughTheJoinTableInOneQuery() {
        Compilation c = withTags("@Via(table = \"user_tags\", from = \"user_id\", to = \"tag_id\") List<Tag> tags", List.of());
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Users_Impl");
        assertTrue(impl.contains("\"select t.id, t.label, j.user_id as marlin_via_key from tags t join user_tags j on j.tag_id ="
            + " t.id where j.user_id = any(?) order by t.id\""), impl);
        assertTrue(impl.contains("// tags: user_tags.user_id = users.id, user_tags.tag_id = tags.id"), impl);
        assertTrue(impl.contains("dev.blackmarlin.data.Repositories.groupedBy(tagsPairs, dev.blackmarlin.data.Repositories.values(tagsPairs))"), impl);
    }

    @Test
    void manyToManyFindsTheJoinColumnsInTheSnapshot() {
        String userTags = table("user_tags", List.of(column("user_id", "uuid", false), column("tag_id", "uuid", false)),
            List.of(), fk("user_id", "users", "id"), fk("tag_id", "tags", "id"));
        String tags = table("tags", List.of(column("id", "uuid", false), column("label", "text", true)), List.of());
        Compilation c = withTags("@Via(table = \"user_tags\") List<Tag> tags", snapshot(usersTable(List.of()), tags, userTags));
        c.assertSucceeded();
        assertTrue(c.generatedSource("shop.Users_Impl").contains("join user_tags j on j.tag_id = t.id where j.user_id = any(?)"));
    }

    @Test
    void manyToManyWithoutTheSnapshotNeedsTheColumns() {
        withTags("@Via(table = \"user_tags\") List<Tag> tags", List.of())
            .assertError("UserTags.tags needs the join table's columns: this build has no db/schema.json",
                "@Via(table = \"user_tags\", from = \"user_id\", to = \"tag_id\")");
    }

    @Test
    void manyToManyWithoutForeignKeysNamesThem() {
        String tags = table("tags", List.of(column("id", "uuid", false), column("label", "text", true)), List.of());
        withTags("@Via(table = \"user_tags\") List<Tag> tags", snapshot(usersTable(List.of()), tags))
            .assertError("UserTags.tags can't tell which of user_tags's columns hold the User and the Tag: db/schema.json has no"
                + " foreign key from user_tags to users.", "Name them: @Via(table = \"user_tags\", from = \"user_id\"");
    }

    @Test
    void aJoinTableLinksMany() {
        withTags("@Via(table = \"user_tags\", from = \"user_id\", to = \"tag_id\") Tag tag", List.of())
            .assertError("UserTags.tag goes through the join table user_tags, which links many Tag rows to each User."
                + " Make it List<Tag>.");
    }

    @Test
    void aColumnOrATableNotBoth() {
        withTags("@Via(value = \"user_id\", table = \"user_tags\") List<Tag> tags", List.of())
            .assertError("UserTags.tags has @Via with both a column and a table", "remove one");
    }

    @Test
    void fromAndToNeedATable() {
        withTags("@Via(from = \"user_id\") List<Tag> tags", List.of())
            .assertError("UserTags.tags has @Via from or to, which name a join table's columns, but no table");
    }

    @Test
    void fromAndToGoTogether() {
        withTags("@Via(table = \"user_tags\", from = \"user_id\") List<Tag> tags", List.of())
            .assertError("UserTags.tags names only from of the join table's columns. Name both");
    }

    @Test
    void viaNeedsAColumnOrATable() {
        withTags("@Via List<Tag> tags", List.of())
            .assertError("UserTags.tags has @Via without a column or a table", "@Via(table = \"...\")");
    }

    @Test
    void joinTableNamesAreIdentifiers() {
        withTags("@Via(table = \"user tags\", from = \"user_id\", to = \"tag_id\") List<Tag> tags", List.of())
            .assertError("but those aren't table and column names");
    }

    // ------------------------------------------------------------------ @Column(unique = true) (ADR 0083)

    @Test
    void aUniqueColumnNeedsAUniqueIndex() {
        String user = USER.formatted("", "").replace("String email,", "@Column(unique = true) String email,");
        compile(user, snapshot(usersTable(List.of())))
            .assertError("users needs the unique index (email) for @Column(unique = true) on User.email.",
                "Run `marlin g migration` to draft it, or remove unique = true.");
        compile(user, snapshot(usersTable(List.of(index("users_email_key", List.of("email"), true, "btree", null)))))
            .assertSucceeded();
        Compilation both = compile(USER.formatted("", "@Unique").replace("String email,", "@Column(unique = true) String email,"),
            snapshot(usersTable(List.of(index("users_email_key", List.of("email"), true, "btree", null)))));
        both.assertSucceeded();
    }
}
