package dev.blackmarlin.processor;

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

/** @Table records checked against db/schema.json, the snapshot `marlin db sync` writes. */
class SchemaCheckTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.math.BigDecimal;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String MIGRATION = "create table orders (id uuid primary key);\n";

    /** The columns of the orders table that {@link #ORDER} matches. */
    private static final List<String> ORDERS_COLUMNS = List.of(
        column("id", "uuid", false, null),
        column("customer_email", "character varying(200)", false, null),
        column("status", "text", false, "'NEW'::text"),
        column("total", "numeric(12,2)", false, null),
        column("tags", "text[]", false, "'{}'::text[]"),
        column("note", "text", true, null),
        column("version", "bigint", false, "0"),
        column("created_at", "timestamp with time zone", false, "now()"));

    private static final String ORDER = """
        @Table("orders")
        public record Order(
            @Id UUID id,
            String customerEmail,
            Status status,
            BigDecimal total,
            List<String> tags,
            String note,
            @Version long version,
            @CreatedAt Instant createdAt) {

            public enum Status { NEW, PAID }
        }
        """;

    private static final String ORDERS = """
        @Repository
        public interface Orders extends CrudRepository<Order, UUID> {
        }
        """;

    private static String column(String name, String type, boolean nullable, String defaultValue) {
        return column(name, type, nullable, defaultValue, false, false, false);
    }

    private static String column(String name, String type, boolean nullable, String defaultValue, boolean isEnum,
                                 boolean identity, boolean generated) {
        return """
            {"name": "%s", "type": "%s", "enum": %s, "nullable": %s, "default": %s, "identity": %s, "generated": %s}"""
            .formatted(name, type, isEnum, nullable, defaultValue == null ? "null" : "\"" + defaultValue + "\"", identity,
                generated);
    }

    private static String table(String name, List<String> columns, String... primaryKey) {
        List<String> key = new ArrayList<>();
        for (String k : primaryKey) {
            key.add("\"" + k + "\"");
        }
        return """
            {"schema": "public", "name": "%s", "columns": [%s], "primaryKey": [%s], "unique": [], "foreignKeys": []}"""
            .formatted(name, String.join(", ", columns), String.join(", ", key));
    }

    /** A project folder with one migration and a matching (or given) snapshot. */
    private record Project(Path schema, Path migrations) {

        List<String> options() {
            return List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations);
        }
    }

    private static Project project(String... tables) {
        return projectWithQueries("", tables);
    }

    /** Like {@link #project}, with {@code queries} as the snapshot's described queries (JSON array items). */
    private static Project projectWithQueries(String queries, String... tables) {
        try {
            Path root = Files.createTempDirectory("marlin-schema-test");
            Path migrations = Files.createDirectories(root.resolve("src/main/resources/db/migration"));
            Files.writeString(migrations.resolve("V1__create_orders.sql"), MIGRATION);
            Path schema = Files.createDirectories(root.resolve("db")).resolve("schema.json");
            Files.writeString(schema, snapshot(List.of(Map.entry("V1__create_orders.sql", sha256(MIGRATION))), tables)
                .replace("\"queries\": []", "\"queries\": [" + queries + "]"));
            return new Project(schema, migrations);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String snapshot(List<Map.Entry<String, String>> migrations, String... tables) {
        List<String> files = migrations.stream()
            .map(m -> "{\"file\": \"" + m.getKey() + "\", \"sha256\": \"" + m.getValue() + "\"}").toList();
        return """
            {
              "version": 1,
              "comment": "Written by marlin db sync \\"from\\" the migrations below.",
              "postgres": "17.2",
              "migrations": [%s],
              "enums": {"public.order_status": ["NEW", "PAID"]},
              "tables": [%s],
              "queries": []
            }
            """.formatted(String.join(", ", files), String.join(", ", tables));
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Compilation compile(Project project, String order) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + order);
        sources.put("shop.Orders", IMPORTS + ORDERS);
        return Compilation.compile(sources, project.options());
    }

    private static List<String> with(List<String> columns, String name, String replacement) {
        List<String> out = new ArrayList<>();
        for (String c : columns) {
            if (!c.contains("\"name\": \"" + name + "\"")) {
                out.add(c);
            } else if (replacement != null) {
                out.add(replacement);
            }
        }
        return out;
    }

    @Test
    void aMatchingSchemaCompiles() {
        compile(project(table("orders", ORDERS_COLUMNS, "id")), ORDER).assertSucceeded();
    }

    @Test
    void withoutTheOptionsNothingIsChecked() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + ORDER.replace("\"orders\"", "\"no_such_table\""));
        sources.put("shop.Orders", IMPORTS + ORDERS);
        Compilation.compile(sources).assertSucceeded();
    }

    @Test
    void anUnknownTableSuggestsTheClosestName() {
        compile(project(table("orders", ORDERS_COLUMNS, "id")), ORDER.replace("\"orders\"", "\"order\""))
            .assertError("Order is @Table(\"order\"), but db/schema.json has no table order.", "Did you mean orders?",
                "marlin db sync");
    }

    @Test
    void anUnknownColumnSuggestsTheClosestName() {
        compile(project(table("orders", with(ORDERS_COLUMNS, "customer_email", column("customer_mail", "text", false, null)),
                "id")), ORDER)
            .assertError("Order.customerEmail maps to column customer_email, which orders doesn't have.",
                "Did you mean customer_mail?", "@Column");
    }

    @Test
    void aTypeThatDoesNotFitTheColumnFails() {
        compile(project(table("orders", with(ORDERS_COLUMNS, "total", column("total", "double precision", false, null)),
                "id")), ORDER)
            .assertError("Order.total (BigDecimal) maps to orders.total, which is double precision.",
                "Make the component double", "change the column to numeric");
    }

    @Test
    void anEncryptedComponentOnATextColumnAsksForBytea() {
        Compilation c = compile(project(table("orders", ORDERS_COLUMNS, "id")),
            ORDER.replace("String note,", "@Encrypt String note,"));
        c.assertError("Order.note is stored encrypted, as bytea, but orders.note is text.",
            "Change the column to bytea", "or remove @Encrypt.");
        assertTrue(c.errors().stream().noneMatch(e -> e.contains("Make the component")), String.valueOf(c.errors()));
    }

    @Test
    void aPrimitiveOnANullableColumnFails() {
        String order = ORDER.replace("String note,", "int note,");
        compile(project(table("orders", with(ORDERS_COLUMNS, "note", column("note", "integer", true, null)), "id")), order)
            .assertError("Order.note (int) maps to orders.note, which allows null", "Use Integer", "add NOT NULL");
    }

    @Test
    void aNullableVersionColumnFails() {
        compile(project(table("orders", with(ORDERS_COLUMNS, "version", column("version", "bigint", true, "0")), "id")), ORDER)
            .assertError("Order.version", "A @Version column must be NOT NULL");
    }

    @Test
    void aRequiredColumnTheRecordDoesNotMapFails() {
        List<String> columns = new ArrayList<>(ORDERS_COLUMNS);
        columns.add(column("customer_id", "uuid", false, null));
        compile(project(table("orders", columns, "id")), ORDER)
            .assertError("orders.customer_id is NOT NULL with no default, but Order has no component for it",
                "Add `UUID customerId` to Order");
    }

    @Test
    void theIdMustBeThePrimaryKey() {
        compile(project(table("orders", ORDERS_COLUMNS)), ORDER)
            .assertError("Order.id is the @Id, but orders has no primary key. Add PRIMARY KEY (id)");
        compile(project(table("orders", ORDERS_COLUMNS, "id", "customer_email")), ORDER)
            .assertError("the primary key of orders is (id, customer_email)", "make it PRIMARY KEY (id)");
    }

    @Test
    void aGeneratedIdNeedsADefaultOrIdentity() {
        String order = ORDER.replace("@Id UUID id", "@Id Long id");
        String orders = ORDERS.replace("CrudRepository<Order, UUID>", "CrudRepository<Order, Long>");
        Project project = project(table("orders", with(ORDERS_COLUMNS, "id", column("id", "bigint", false, null)), "id"));
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + order);
        sources.put("shop.Orders", IMPORTS + orders);
        Compilation.compile(sources, project.options())
            .assertError("Order.id (Long) is the @Id, so a null id means the database generates it",
                "has no default or identity", "generated by default as identity");

        Project identity = project(table("orders",
            with(ORDERS_COLUMNS, "id", column("id", "bigint", false, null, false, true, false)), "id"));
        Compilation.compile(sources, identity.options()).assertSucceeded();
    }

    @Test
    void aGeneratedColumnCannotBeMapped() {
        compile(project(table("orders",
                with(ORDERS_COLUMNS, "note", column("note", "text", true, "upper(customer_email)", false, false, true)), "id")),
            ORDER)
            .assertError("orders.note is a generated column", "Remove note from Order");
    }

    @Test
    void aPostgresEnumColumnFailsWithTheFix() {
        compile(project(table("orders",
                with(ORDERS_COLUMNS, "status", column("status", "order_status", false, null, true, false, false)), "id")),
            ORDER)
            .assertError("orders.status is the Postgres enum order_status", "change the column to text with a check constraint");
    }

    @Test
    void aStaleSnapshotFailsTheBuildAndNamesTheCommand() throws IOException {
        Project project = project(table("orders", ORDERS_COLUMNS, "id"));
        Files.writeString(project.migrations().resolve("V2__add_notes.sql"), "alter table orders add column x text;\n");
        Files.writeString(project.migrations().resolve("V1__create_orders.sql"), MIGRATION + "-- edited\n");
        String error = compile(project, ORDER)
            .assertError("db/schema.json is out of date", "V1__create_orders.sql changed", "V2__add_notes.sql is new",
                "Run `marlin db sync`, then commit db/schema.json.");
        assertTrue(!error.contains("was removed"), error);

        Files.delete(project.migrations().resolve("V1__create_orders.sql"));
        Files.delete(project.migrations().resolve("V2__add_notes.sql"));
        compile(project, ORDER).assertError("V1__create_orders.sql was removed");
    }

    @Test
    void whatNeedsAFailedRepositoryIsNotReportedAsMissingIt() {
        Project project = project(table("orders", ORDERS_COLUMNS, "id"));
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + ORDER.replace("String note,", "String notes,"));
        sources.put("shop.Orders", IMPORTS + ORDERS);
        sources.put("shop.OrderService", IMPORTS + """
            public final class OrderService {
                public OrderService(Orders orders) {
                }
            }
            """);
        sources.put("shop.AppModule", IMPORTS + """
            @dev.blackmarlin.annotations.Module(providers = {Orders.class, OrderService.class}, exports = Orders.class)
            public final class AppModule {
                @dev.blackmarlin.annotations.Provides
                static Db db(dev.blackmarlin.core.config.Config config) {
                    return Db.builder().fromConfig(config, "db").build();
                }
            }
            """);
        Compilation compilation = Compilation.compile(sources, project.options());
        compilation.assertError("Order.notes maps to column notes", "Did you mean note?");
        assertTrue(compilation.errors().stream().noneMatch(e -> e.contains("doesn't provide it") || e.contains("exports Orders")),
            compilation.errors().toString());
    }

    @Test
    void aMissingSnapshotWarnsAndAMalformedOneFails() throws IOException {
        Project project = project(table("orders", ORDERS_COLUMNS, "id"));
        Files.delete(project.schema());
        Compilation missing = compile(project, ORDER);
        missing.assertSucceeded();
        missing.assertWarning("doesn't exist", "Run `marlin db sync`");

        Files.writeString(project.schema(), "{\"version\": 1, \"tables\": [");
        compile(project, ORDER).assertError("can't be read", "Run `marlin db sync`");
    }

    // ------------------------------------------------------------------ @Query

    private static final String QUERIES = """
        @Repository
        public interface Orders extends CrudRepository<Order, UUID> {

            @Query("status = :status order by created_at desc")
            List<Order> byStatus(Order.Status status);

            @Query("select id, customer_email, total from orders where created_at > :since")
            List<Summary> since(Instant since);

            @Query("select count(*) from orders where (:email is null or customer_email = :email)")
            long countFor(String email);

            @Query("update orders set note = :note where id = :id")
            int annotate(UUID id, String note);
        }
        """;

    private static final String SUMMARY = "public record Summary(UUID id, String customerEmail, BigDecimal total) {\n}\n";

    /** What Postgres says about each query, by method name; methods not listed describe cleanly. */
    private static final Map<String, String> CLEAN = Map.of(
        "byStatus", "\"columns\": [{\"name\": \"id\", \"type\": \"uuid\"}]",
        "since", "\"columns\": [{\"name\": \"id\", \"type\": \"uuid\"}, {\"name\": \"customer_email\", \"type\":"
            + " \"character varying(200)\"}, {\"name\": \"total\", \"type\": \"numeric(12,2)\"}]",
        "countFor", "\"columns\": [{\"name\": \"count\", \"type\": \"bigint\"}]",
        "annotate", "\"columns\": null");

    private static Map<String, String> sources(String repository) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + ORDER);
        sources.put("shop.Summary", IMPORTS + SUMMARY);
        sources.put("shop.Orders", IMPORTS + repository);
        return sources;
    }

    /** Compiles as {@code marlin db sync} does and returns the queries the processor wrote. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> syncedQueries(String repository) throws IOException {
        Path file = Files.createTempDirectory("marlin-sync").resolve("build/marlin/queries.json");
        // A stale snapshot doesn't matter in sync mode: nothing is checked.
        Project stale = project();
        Compilation.compile(sources(repository), List.of("-Amarlin.sync=" + file, "-Amarlin.schema=" + stale.schema(),
            "-Amarlin.migrations=" + stale.migrations())).assertSucceeded();
        Map<String, Object> root = (Map<String, Object>) new SchemaCheck.JsonReader(Files.readString(file)).read();
        return (List<Map<String, Object>>) root.get("queries");
    }

    /** The snapshot's query entries: each synced query with {@link #CLEAN}'s answer, or the override for its method. */
    @SuppressWarnings("unchecked")
    private static String described(List<Map<String, Object>> queries, Map<String, String> overrides) {
        List<String> entries = new ArrayList<>();
        for (Map<String, Object> q : queries) {
            String method = ((String) q.get("method")).replace("Orders.", "");
            List<String> params = new ArrayList<>();
            for (Object p : (List<Object>) q.get("params")) {
                Map<String, Object> m = (Map<String, Object>) p;
                params.add("{\"name\": " + SchemaCheck.quote((String) m.get("name")) + ", \"type\": "
                    + SchemaCheck.quote((String) m.get("type")) + ", \"nullable\": " + m.get("nullable") + "}");
            }
            entries.add("{\"key\": " + SchemaCheck.quote((String) q.get("key")) + ", \"method\": "
                + SchemaCheck.quote((String) q.get("method")) + ", \"sql\": " + SchemaCheck.quote((String) q.get("sql"))
                + ", \"params\": [" + String.join(", ", params) + "], " + overrides.getOrDefault(method, CLEAN.get(method))
                + "}");
        }
        return String.join(",\n", entries);
    }

    private static Compilation compileQueries(String repository, Map<String, String> overrides) throws IOException {
        Project project = projectWithQueries(described(syncedQueries(repository), overrides), table("orders", ORDERS_COLUMNS, "id"));
        return Compilation.compile(sources(repository), project.options());
    }

    @Test
    void syncModeWritesEachQueryAsPostgresWillSeeIt() throws IOException {
        Map<String, Map<String, Object>> byMethod = new LinkedHashMap<>();
        syncedQueries(QUERIES).forEach(q -> byMethod.put((String) q.get("method"), q));
        assertTrue(byMethod.keySet().containsAll(List.of("Orders.byStatus", "Orders.since", "Orders.countFor", "Orders.annotate")),
            byMethod.toString());
        // The short form is described as the select it becomes.
        assertTrue(((String) byMethod.get("Orders.byStatus").get("sql"))
            .matches("select id, .* from orders where status = \\$1 order by created_at desc"), byMethod.toString());
        assertTrue(byMethod.get("Orders.byStatus").get("params").toString().contains("type=character varying, nullable=true"),
            byMethod.toString());
        assertTrue(byMethod.get("Orders.since").get("params").toString().contains("timestamp with time zone"), byMethod.toString());
        assertTrue(((String) byMethod.get("Orders.countFor").get("sql")).contains("($1 is null or customer_email = $2)"),
            byMethod.toString());
        assertTrue(((String) byMethod.get("Orders.annotate").get("key")).equals("shop.Orders#annotate(UUID,String)"),
            byMethod.toString());
    }

    @Test
    void describedQueriesThatFitCompile() throws IOException {
        compileQueries(QUERIES, Map.of()).assertSucceeded();
    }

    @Test
    void aQueryTheSnapshotHasNotSeenFails() throws IOException {
        List<Map<String, Object>> synced = syncedQueries(QUERIES);
        Project project = projectWithQueries(described(synced, Map.of()), table("orders", ORDERS_COLUMNS, "id"));
        String added = QUERIES.replace("    @Query(\"update", """
                    @Query("status = 'PAID'")
                    List<Order> paid();

                    @Query("update""");
        Compilation.compile(sources(added), project.options())
            .assertError("The @Query on Orders.paid isn't in db/schema.json yet", "Run `marlin db sync`, then commit");

        String changed = QUERIES.replace("created_at > :since", "created_at >= :since");
        Compilation.compile(sources(changed), project.options())
            .assertError("The @Query on Orders.since changed since the last `marlin db sync`");

        String retyped = QUERIES.replace("long countFor(String email)", "long countFor(UUID email)");
        Compilation.compile(sources(retyped), project.options())
            .assertError("The @Query on Orders.countFor changed since the last `marlin db sync`");
    }

    @Test
    void sqlPostgresRejectsFailsAtTheMethod() throws IOException {
        compileQueries(QUERIES, Map.of("since", """
                "columns": null, "error": {"message": "operator does not exist: timestamp with time zone > character varying",
                "hint": "No operator matches the given name and argument types."}"""))
            .assertError("The @Query on Orders.since fails in Postgres: operator does not exist",
                "Parameters are sent as :since timestamp with time zone.",
                "Fix the SQL, or give a parameter the Java type of what it's compared with, then run `marlin db sync`.");
    }

    @Test
    void aQueryThatFailsWithANullParameterNamesTheCast() throws IOException {
        compileQueries(QUERIES, Map.of("countFor", """
                "columns": [{"name": "count", "type": "bigint"}], "nullError": {"message":
                "could not determine data type of parameter $1", "hint": null}"""))
            .assertError("The @Query on Orders.countFor works while every parameter has a value, but fails when :email is null",
                "Cast the parameter, such as :email::text,");
    }

    @Test
    void resultColumnsMustMatchTheRecord() throws IOException {
        compileQueries(QUERIES, Map.of("since", """
                "columns": [{"name": "id", "type": "uuid"}, {"name": "email", "type": "text"},
                {"name": "total", "type": "numeric"}]"""))
            .assertError("Summary.customerEmail reads column customer_email, but the SQL of Orders.since returns id, email, total.",
                "as customer_email");
        compileQueries(QUERIES, Map.of("since", """
                "columns": [{"name": "id", "type": "uuid"}, {"name": "customer_email", "type": "text"},
                {"name": "total", "type": "double precision"}]"""))
            .assertError("Summary.total (BigDecimal) reads column total, which the SQL of Orders.since returns as double precision.",
                "Make the component double", "total::numeric");
    }

    @Test
    void aScalarResultMustFitItsType() throws IOException {
        String repository = QUERIES.replace("long countFor(String email)", "int countFor(String email)");
        compileQueries(repository, Map.of())
            .assertError("countFor's result (int) reads column count, which the SQL of Orders.countFor returns as bigint.",
                "Make the component long");
    }

    // ------------------------------------------------------------------ drafting migrations (marlin g migration)

    private static final String NULLABLE = """
        @java.lang.annotation.Target(java.lang.annotation.ElementType.RECORD_COMPONENT)
        public @interface Nullable {
        }
        """;

    /** {@link #ORDER} with its note marked nullable, as a draft reads it. */
    private static final String DRAFT_ORDER = ORDER.replace("String note,", "@Nullable String note,");

    /** The SQL a draft build writes; the build itself must pass. */
    private static String draft(Project project, String order, String... extraNamesAndCode) {
        try {
            Path file = Files.createTempDirectory("marlin-draft-test").resolve("draft.sql");
            Map<String, String> sources = new LinkedHashMap<>();
            sources.put("shop.Nullable", IMPORTS + NULLABLE);
            sources.put("shop.Order", IMPORTS + order);
            sources.put("shop.Orders", IMPORTS + ORDERS);
            for (int i = 0; i < extraNamesAndCode.length; i += 2) {
                sources.put("shop." + extraNamesAndCode[i], IMPORTS + extraNamesAndCode[i + 1]);
            }
            List<String> options = new ArrayList<>(project.options());
            options.add("-Amarlin.draft=" + file);
            Compilation.compile(sources, options).assertSucceeded();
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void assertContains(String text, String... parts) {
        for (String part : parts) {
            assertTrue(text.contains(part), "expected\n" + part + "\nin\n" + text);
        }
    }

    @Test
    void aDraftCreatesAMissingTable() {
        assertContains(draft(project(), DRAFT_ORDER), """
            -- Order
            create table orders (
                id uuid primary key,
                customer_email text not null,
                status text not null check (status in ('NEW', 'PAID')),
                total numeric not null,
                tags text[] not null default '{}',
                note text,
                version bigint not null default 0,
                created_at timestamp with time zone not null default now()
            );""");
    }

    @Test
    void aDraftChecksStoredValues() {
        String coded = DRAFT_ORDER.replace("public enum Status { NEW, PAID }", "public enum Status { @Stored(\"N\") NEW, @Stored(\"P\") PAID }");
        assertContains(draft(project(), coded), "    status text not null check (status in ('N', 'P')),");
        String numbered = DRAFT_ORDER.replace("public enum Status { NEW, PAID }", "public enum Status { @Stored(\"1\") NEW, @Stored(\"2\") PAID }");
        assertContains(draft(project(), numbered), "    status smallint not null check (status in (1, 2)),");
    }

    @Test
    void storedNumbersNeedANumericColumn() {
        String numbered = ORDER.replace("public enum Status { NEW, PAID }", "public enum Status { @Stored(\"1\") NEW, @Stored(\"2\") PAID }");
        compile(project(table("orders", ORDERS_COLUMNS, "id")), numbered)
            .assertError("Order.status is a Status, whose @Stored values are numbers (1, 2), but orders.status is text.",
                "Change the column to smallint in a new migration, or store text values");
        List<String> numeric = with(ORDERS_COLUMNS, "status", column("status", "smallint", false, null));
        compile(project(table("orders", numeric, "id")), numbered).assertSucceeded();
        String coded = ORDER.replace("public enum Status { NEW, PAID }", "public enum Status { @Stored(\"N\") NEW, @Stored(\"P\") PAID }");
        compile(project(table("orders", numeric, "id")), coded)
            .assertError("Order.status is a Status, whose @Stored values are text ('N', 'P'), but orders.status is smallint.",
                "Store numbers, such as @Stored(\"1\"), or change the column to text");
    }

    @Test
    void aDraftAddsMissingColumnsWithValuesForExistingRows() {
        List<String> columns = with(with(with(ORDERS_COLUMNS, "note", null), "total", null), "status", null);
        assertContains(draft(project(table("orders", columns, "id")), DRAFT_ORDER),
            "-- Order.status: rows that already exist get 'NEW'.\nalter table orders add column status text not null default"
                + " 'NEW' check (status in ('NEW', 'PAID'));",
            "-- Order.total: rows that already exist get 0.\nalter table orders add column total numeric not null default 0;",
            "-- Order.note\nalter table orders add column note text;");
    }

    @Test
    void aDraftSaysWhenExistingRowsHaveNoValue() {
        String order = DRAFT_ORDER.replace("@Id UUID id,", "@Id UUID id,\n    UUID customerId,");
        assertContains(draft(project(table("orders", ORDERS_COLUMNS, "id")), order),
            "-- Order.customerId: rows that already exist need a value. This fails if orders has rows: add a default, or add"
                + " the column as null, fill it, then set not null.\nalter table orders add column customer_id uuid not null;");
    }

    @Test
    void aDraftFixesTypesNullsEnumsAndUnmappedColumns() {
        List<String> columns = new ArrayList<>(with(with(ORDERS_COLUMNS, "total", column("total", "text", false, null)),
            "version", column("version", "bigint", true, "0")));
        columns = with(columns, "status", column("status", "order_status", false, null, true, false, false));
        columns.add(column("legacy_code", "text", false, null));
        assertContains(draft(project(table("orders", columns, "id")), DRAFT_ORDER),
            "alter table orders alter column total type numeric using total::numeric;",
            "alter table orders alter column version set not null;",
            "alter table orders alter column status type text using status::text;\nalter table orders add check (status in"
                + " ('NEW', 'PAID'));",
            "-- Order has no component for legacy_code, so inserts leave it empty. Or drop it: alter table orders drop column"
                + " legacy_code;\nalter table orders alter column legacy_code drop not null;");
    }

    @Test
    void aDraftNumbersADatabaseGeneratedIdAfterTheHighestOne() {
        String events = table("events", List.of(column("id", "bigint", false, null), column("name", "text", false, null)), "id");
        String sql = draft(project(table("orders", ORDERS_COLUMNS, "id"), events), DRAFT_ORDER, "Event", """
            @Table("events")
            public record Event(@Id Long id, String name) {
            }
            """, "Events", """
            @Repository
            public interface Events extends CrudRepository<Event, Long> {
            }
            """);
        assertContains(sql, "alter table events alter column id add generated by default as identity;\nselect"
            + " setval(pg_get_serial_sequence('events', 'id'), coalesce(max(id), 0) + 1, false) from events;");
    }

    @Test
    void aDraftOfAMatchingSchemaIsEmpty() {
        assertTrue(draft(project(table("orders", ORDERS_COLUMNS, "id")), ORDER).isEmpty());
    }

    @Test
    void whatAMigrationCantFixStillFailsADraft() {
        Project project = project(table("orders", ORDERS_COLUMNS));
        List<String> options = new ArrayList<>(project.options());
        options.add("-Amarlin.draft=" + project.schema().resolveSibling("draft.sql"));
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + ORDER);
        sources.put("shop.Orders", IMPORTS + ORDERS);
        Compilation.compile(sources, options).assertError("Order.id is the @Id, but orders has no primary key.");
    }

    // ------------------------------------------------------------------ soft delete and authors

    /** {@link #ORDER} with who created and changed it, and soft delete. */
    private static final String AUDITED_ORDER = ORDER.replace("@CreatedAt Instant createdAt)",
        "@CreatedAt Instant createdAt,\n    @CreatedBy String createdBy,\n    @UpdatedBy String updatedBy,\n"
            + "    @DeletedAt Instant deletedAt)");

    private static List<String> auditedColumns(boolean deletedAtNullable) {
        List<String> columns = new ArrayList<>(ORDERS_COLUMNS);
        columns.add(column("created_by", "text", true, null));
        columns.add(column("updated_by", "text", true, null));
        columns.add(column("deleted_at", "timestamp with time zone", deletedAtNullable, null));
        return columns;
    }

    @Test
    void aDeletedAtColumnMustAllowNull() {
        compile(project(table("orders", auditedColumns(true), "id")), AUDITED_ORDER).assertSucceeded();
        compile(project(table("orders", auditedColumns(false), "id")), AUDITED_ORDER)
            .assertError("Order.deletedAt is @DeletedAt, so live rows hold null, but orders.deleted_at is NOT NULL.",
                "Run `marlin g migration` to draft `alter table orders alter column deleted_at drop not null`");
    }

    @Test
    void aDraftAddsAuthorsAndTheDeletionTimeAsNullable() {
        String order = AUDITED_ORDER.replace("String note,", "@Nullable String note,");
        assertContains(draft(project(table("orders", ORDERS_COLUMNS, "id")), order),
            "alter table orders add column created_by text;",
            "alter table orders add column updated_by text;",
            "alter table orders add column deleted_at timestamp with time zone;");
        assertContains(draft(project(table("orders", auditedColumns(false), "id")), order),
            "-- Order.deletedAt is @DeletedAt: live rows hold null.\nalter table orders alter column deleted_at drop not null;");
    }

    // ------------------------------------------------------------------ @Column rules (ADR 0083)

    /** A column as marlin db sync writes it since ADR 0083: with its size in the type and its comment. */
    private static String detailed(String name, String type, boolean nullable, String defaultValue, String comment) {
        String c = column(name, type, nullable, defaultValue);
        return c.substring(0, c.length() - 1) + ", \"comment\": " + (comment == null ? "null" : "\"" + comment + "\"") + "}";
    }

    /** {@link #ORDERS_COLUMNS} as a current marlin db sync writes them. */
    private static List<String> detailedColumns() {
        return ORDERS_COLUMNS.stream().map(c -> c.substring(0, c.length() - 1) + ", \"comment\": null}").toList();
    }

    @Test
    void columnAttributesThatMatchCompile() {
        String order = ORDER.replace("String customerEmail,", "@Column(length = 200, unique = true) String customerEmail,")
            .replace("BigDecimal total,", "@Column(precision = 12, scale = 2) BigDecimal total,")
            .replace("String note,", "@Column(nullable = true) String note,");
        compile(project(table("orders", detailedColumns(), "id")), order).assertSucceeded();
    }

    @Test
    void theNameCanBeValueOrName() {
        String order = ORDER.replace("String customerEmail,", "@Column(name = \"customer_email\") String email,");
        compile(project(table("orders", ORDERS_COLUMNS, "id")), order).assertSucceeded();
        compile(project(table("orders", ORDERS_COLUMNS, "id")),
            ORDER.replace("String customerEmail,", "@Column(value = \"customer_email\", name = \"customer_email\") String email,"))
            .assertError("@Column on Order.email sets both value and name, which are the same thing. Keep one:");
        compile(project(table("orders", ORDERS_COLUMNS, "id")),
            ORDER.replace("String customerEmail,", "@Column(name = \" \") String customerEmail,"))
            .assertError("@Column on Order.customerEmail has an empty name.", "leave name out to use customer_email");
    }

    @Test
    void attributesMustFitTheComponent() {
        Project project = project(table("orders", detailedColumns(), "id"));
        compile(project, ORDER.replace("BigDecimal total,", "@Column(length = 12) BigDecimal total,"))
            .assertError("@Column(length = 12) on Order.total goes on a String, but it's BigDecimal.",
                "use precision and scale for a BigDecimal.");
        compile(project, ORDER.replace("String customerEmail,", "@Column(precision = 10) String customerEmail,"))
            .assertError("@Column precision and scale on Order.customerEmail go on a BigDecimal or Money, but it's String.",
                "use length for a String.");
        compile(project, ORDER.replace("String customerEmail,", "@Column(length = 0) String customerEmail,"))
            .assertError("@Column(length = 0) on Order.customerEmail can't hold any text. Use 1 or more.");
        compile(project, ORDER.replace("BigDecimal total,", "@Column(scale = 2) BigDecimal total,"))
            .assertError("@Column(scale = 2) on Order.total needs a precision too", "@Column(precision = 19, scale = 2)");
        compile(project, ORDER.replace("BigDecimal total,", "@Column(precision = 2, scale = 4) BigDecimal total,"))
            .assertError("@Column(precision = 2, scale = 4) on Order.total isn't a numeric Postgres can make.");
        compile(project, ORDER.replace("@Version long version,", "@Column(nullable = true) @Version long version,"))
            .assertError("@Column(nullable = true) on Order.version can't hold null: it's a long. Use Long");
    }

    @Test
    void aNullableComponentOnANotNullColumnFails() {
        String order = ORDER.replace("String customerEmail,", "@Column(nullable = true) String customerEmail,");
        compile(project(table("orders", ORDERS_COLUMNS, "id")), order)
            .assertError("orders.customer_email is NOT NULL, but Order.customerEmail has @Column(nullable = true).",
                "Change the column in a new migration (`marlin g migration` drafts it), or change the attribute.");
        assertContains(draft(project(table("orders", ORDERS_COLUMNS, "id")), order),
            "-- Order.customerEmail is @Column(nullable = true).\nalter table orders alter column customer_email drop not null;");
    }

    @Test
    void aShorterColumnThanTheLengthFails() {
        String order = ORDER.replace("String customerEmail,", "@Column(length = 320) String customerEmail,");
        compile(project(table("orders", detailedColumns(), "id")), order)
            .assertError("orders.customer_email is character varying(200), but Order.customerEmail has @Column(length = 320).");
        assertContains(draft(project(table("orders", detailedColumns(), "id")), order),
            "alter table orders alter column customer_email type character varying(320);");
        compile(project(table("orders", detailedColumns(), "id")),
            ORDER.replace("String customerEmail,", "@Column(length = 80) String customerEmail,")).assertSucceeded();
    }

    @Test
    void precisionAndScaleMustFit() {
        Project project = project(table("orders", detailedColumns(), "id"));
        compile(project, ORDER.replace("BigDecimal total,", "@Column(precision = 19, scale = 4) BigDecimal total,"))
            .assertError("orders.total is numeric(12,2), but Order.total has @Column(precision = 19, scale = 4).",
                "Change the column in a new migration (`marlin g migration` drafts it), or change the attribute.");
        compile(project, ORDER.replace("BigDecimal total,", "@Column(precision = 10, scale = 2) BigDecimal total,"))
            .assertSucceeded();
        compile(project(table("orders", with(detailedColumns(), "total", detailed("total", "numeric", false, null, null)),
            "id")), ORDER.replace("BigDecimal total,", "@Column(precision = 19, scale = 4) BigDecimal total,")).assertSucceeded();
    }

    @Test
    void aColumnDefinitionIsComparedByItsType() {
        Project project = project(table("orders", detailedColumns(), "id"));
        compile(project, ORDER.replace("BigDecimal total,", "@Column(columnDefinition = \"decimal(12, 2) not null\")"
            + " BigDecimal total,")).assertSucceeded();
        compile(project, ORDER.replace("@CreatedAt Instant createdAt)", "@Column(columnDefinition = \"timestamptz default now()\")"
            + " @CreatedAt Instant createdAt)")).assertSucceeded();
        compile(project, ORDER.replace("BigDecimal total,", "@Column(columnDefinition = \"numeric(19,4)\") BigDecimal total,"))
            .assertError("orders.total is numeric(12,2), but Order.total's columnDefinition starts with numeric(19,4).");
    }

    @Test
    void aDraftUsesSizesDefinitionsAndComments() {
        String order = DRAFT_ORDER.replace("String customerEmail,", "@Column(length = 200, comment = \"Where receipts go\")"
            + " String customerEmail,").replace("BigDecimal total,", "@Column(precision = 19, scale = 4) BigDecimal total,")
            .replace("List<String> tags,", "@Column(columnDefinition = \"text[] not null default '{}'\") List<String> tags,");
        assertContains(draft(project(), order),
            "    customer_email character varying(200) not null,",
            "    total numeric(19,4) not null,",
            "    tags text[] not null default '{}',",
            "comment on column orders.customer_email is 'Where receipts go';");
    }

    @Test
    void aDifferentCommentWarns() {
        String order = ORDER.replace("String note,", "@Column(nullable = true, comment = \"For the courier\") String note,");
        Compilation c = compile(project(table("orders", detailedColumns(), "id")), order);
        c.assertSucceeded();
        c.assertWarning("orders.note's comment is empty, but Order.note says \"For the courier\".",
            "Run `marlin g migration` to draft `comment on column`");
        assertContains(draft(project(table("orders", detailedColumns(), "id")), order),
            "comment on column orders.note is 'For the courier';");
    }

    @Test
    void anOldSnapshotSkipsSizesOnceWithAWarning() {
        Compilation c = compile(project(table("orders", ORDERS_COLUMNS, "id")),
            ORDER.replace("BigDecimal total,", "@Column(precision = 19, scale = 4) BigDecimal total,")
                .replace("String customerEmail,", "@Column(length = 400) String customerEmail,"));
        c.assertSucceeded();
        c.assertWarning("db/schema.json was written before marlin db sync recorded column sizes and comments",
            "Run `marlin db sync` again.");
    }

    @Test
    void aColumnInsertsLeaveOutNeedsADefault() {
        String order = ORDER.replace("String customerEmail,", "@Column(insertable = false) String customerEmail,");
        compile(project(table("orders", ORDERS_COLUMNS, "id")), order)
            .assertError("orders.customer_email is NOT NULL with no default, but Order.customerEmail has"
                + " @Column(insertable = false)", "Give the column a default in a new migration");
        compile(project(table("orders", ORDERS_COLUMNS, "id")),
            ORDER.replace("Status status,", "@Column(insertable = false) Status status,"))
            .assertSucceeded();
    }

    @Test
    void aReadOnlyComponentCanMapAGeneratedColumn() {
        compile(project(table("orders",
                with(ORDERS_COLUMNS, "note", column("note", "text", true, "upper(customer_email)", false, false, true)), "id")),
            ORDER.replace("String note,", "@Column(insertable = false, updatable = false) String note,"))
            .assertSucceeded();
    }
}
