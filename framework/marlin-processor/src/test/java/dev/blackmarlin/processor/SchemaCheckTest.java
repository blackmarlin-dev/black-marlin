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
        try {
            Path root = Files.createTempDirectory("marlin-schema-test");
            Path migrations = Files.createDirectories(root.resolve("src/main/resources/db/migration"));
            Files.writeString(migrations.resolve("V1__create_orders.sql"), MIGRATION);
            Path schema = Files.createDirectories(root.resolve("db")).resolve("schema.json");
            Files.writeString(schema, snapshot(List.of(Map.entry("V1__create_orders.sql", sha256(MIGRATION))), tables));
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
              "tables": [%s]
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
}
