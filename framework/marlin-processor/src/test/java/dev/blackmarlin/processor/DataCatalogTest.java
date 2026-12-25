package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** marlin-data.json: the entities and repositories the Dev UI's Data section shows (ADR 0042). */
class DataCatalogTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String ORDER = """
        @Table("orders")
        @Index("customerId")
        public record Order(@Id UUID id, UUID customerId, @Unique String reference, @Version long version,
                            @CreatedAt Instant createdAt, @Encrypt(searchable = true) String note) {
        }
        """;

    private static final String LINE = """
        @Table("order_lines")
        public record Line(@Id UUID id, UUID orderId, String sku) {
        }
        """;

    private static final String ORDERS = """
        @Repository
        public interface Orders extends CrudRepository<Order, UUID> {
            List<Order> findByCustomerId(UUID customerId);

            @Query("select * from orders where reference like :prefix || '%'")
            List<Order> startingWith(String prefix);

            Optional<OrderWithLines> findLinesById(UUID id);

            List<OrderWithLines> withLines(List<Order> orders);
        }
        """;

    private static final String SHAPE = """
        public record OrderWithLines(Order order, @Via("order_id") List<Line> lines) {
        }
        """;

    private static Compilation compile(List<String> options) {
        return compile(ORDERS, options);
    }

    private static Compilation compile(String orders, List<String> options) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + ORDER);
        sources.put("shop.Line", IMPORTS + LINE);
        sources.put("shop.Orders", IMPORTS + orders);
        sources.put("shop.OrderWithLines", IMPORTS + SHAPE);
        return Compilation.compile(sources, options);
    }

    private static Map<?, ?> catalog(Compilation c) {
        c.assertSucceeded();
        return (Map<?, ?>) new SchemaCheck.JsonReader(c.resource(DataCatalog.FILE)).read();
    }

    private static Map<?, ?> only(Object list) {
        List<?> items = (List<?>) list;
        assertEquals(1, items.size(), String.valueOf(items));
        return (Map<?, ?>) items.getFirst();
    }

    private static Map<?, ?> named(Object list, String key, String value) {
        return ((List<?>) list).stream().map(Map.class::cast).filter(m -> value.equals(m.get(key))).findFirst()
            .orElseThrow(() -> new AssertionError("no " + value + " in " + list));
    }

    @Test
    void entitiesListTheirComponentsColumnsAndMarkers() {
        Map<?, ?> catalog = catalog(compile(List.of()));
        assertNull(catalog.get("schema"));
        // Line has no repository, but a result shape reads it, so it's listed too.
        assertEquals(2, ((List<?>) catalog.get("entities")).size());
        Map<?, ?> order = named(catalog.get("entities"), "name", "Order");
        assertEquals("shop.Order", order.get("type"));
        assertEquals("orders", order.get("table"));
        Map<?, ?> customer = named(order.get("columns"), "component", "customerId");
        assertEquals("customer_id", customer.get("column"));
        assertEquals("UUID", customer.get("javaType"));
        assertNull(customer.get("sqlType"));
        assertEquals(List.of("@Id"), named(order.get("columns"), "component", "id").get("markers"));
        assertEquals(List.of("@Version"), named(order.get("columns"), "component", "version").get("markers"));
        assertEquals(List.of("@Encrypt(searchable, index note_index)"), named(order.get("columns"), "component", "note").get("markers"));
        List<?> declared = (List<?>) order.get("declaredIndexes");
        assertEquals(2, declared.size(), String.valueOf(declared));
        assertEquals(true, named(declared, "name", "orders_reference_key").get("unique"));
        assertEquals("(customer_id)", named(declared, "name", "orders_customer_id_idx").get("definition"));
    }

    @Test
    void enumColumnsListWhatTheyHoldForMarlinSeed() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Ticket", IMPORTS + """
            @Table("tickets")
            public record Ticket(@Id UUID id, State state, Kind kind, String title) {
                public enum State { @Stored("O") OPEN, @Stored("C") CLOSED }
                public enum Kind { BUG, IDEA }
            }
            """);
        sources.put("shop.Tickets", IMPORTS + """
            @Repository
            public interface Tickets extends CrudRepository<Ticket, UUID> {
            }
            """);
        Map<?, ?> ticket = only(catalog(Compilation.compile(sources)).get("entities"));
        assertEquals(List.of("O", "C"), named(ticket.get("columns"), "component", "state").get("values"), "the @Stored codes");
        assertEquals(List.of("BUG", "IDEA"), named(ticket.get("columns"), "component", "kind").get("values"), "the constant names");
        assertNull(named(ticket.get("columns"), "component", "title").get("values"));
    }

    @Test
    void repositoryMethodsNameTheSqlTheyRun() {
        Map<?, ?> orders = only(catalog(compile(List.of())).get("repositories"));
        assertEquals("Orders", orders.get("name"));
        assertEquals("shop.Order", orders.get("entity"));
        Map<?, ?> statements = (Map<?, ?>) orders.get("statements");
        List<?> builtIn = (List<?>) orders.get("builtIn");
        assertTrue(builtIn.contains("FIND_BY_ID"), String.valueOf(builtIn));
        assertTrue(String.valueOf(statements.get("FIND_BY_ID")).startsWith("select "), String.valueOf(statements));

        Map<?, ?> derived = named(orders.get("methods"), "name", "findByCustomerId");
        assertEquals("derived", derived.get("kind"));
        assertEquals("List<Order> findByCustomerId(UUID customerId)", derived.get("signature"));
        List<?> used = (List<?>) derived.get("statements");
        String sql = String.valueOf(statements.get(used.getFirst()));
        assertTrue(sql.contains("where customer_id = ?"), sql);

        Map<?, ?> query = named(orders.get("methods"), "name", "startingWith");
        assertEquals("query", query.get("kind"));
        assertEquals(List.of("STARTING_WITH"), query.get("statements"));
        assertTrue(String.valueOf(statements.get("STARTING_WITH")).contains("like ? || '%'"), String.valueOf(statements));
    }

    @Test
    void aShapeLoadersStatementsCountForEveryMethodThatLoadsIt() {
        Map<?, ?> orders = only(catalog(compile(List.of())).get("repositories"));
        List<?> first = (List<?>) named(orders.get("methods"), "name", "findLinesById").get("statements");
        Map<?, ?> withLines = named(orders.get("methods"), "name", "withLines");
        assertEquals("loads", withLines.get("kind"));
        List<?> second = (List<?>) withLines.get("statements");
        assertEquals(1, second.size(), String.valueOf(second));
        assertTrue(first.containsAll(second), first + " / " + second);
        assertTrue(first.size() > second.size(), "findLinesById also reads the order: " + first);
        assertEquals("FIND_LINES_BY_ID", first.getFirst(), "the order is read first, then its lines");
        String lines = String.valueOf(((Map<?, ?>) orders.get("statements")).get(second.getFirst()));
        assertTrue(lines.contains("from order_lines") && lines.contains("= any(?)"), lines);
    }

    @Test
    void withASnapshotColumnsHaveTheirSqlTypesAndTablesTheirLinksAndIndexes() {
        // Without the @Query, which the snapshot would have to describe.
        String orders = ORDERS.replace("@Query(\"select * from orders where reference like :prefix || '%'\")\n", "")
            .replace("List<Order> startingWith(String prefix);", "");
        Map<?, ?> catalog = catalog(compile(orders, snapshot(
            table("orders", List.of(column("id", "uuid", false, "gen_random_uuid()"), column("customer_id", "uuid", true, null),
                    column("reference", "text", false, null), column("version", "bigint", false, "0"),
                    column("created_at", "timestamp with time zone", false, "now()"), column("note", "bytea", true, null),
                    column("note_index", "bytea", true, null)),
                List.of(index("orders_customer_id_idx", "customer_id", false), index("orders_reference_key", "reference", true),
                    index("orders_legacy_idx", "created_at", false))),
            table("order_lines", List.of(column("id", "uuid", false, null), column("order_id", "uuid", false, null),
                    column("sku", "text", false, null)), List.of(),
                "{\"name\": \"order_lines_order_id_fkey\", \"columns\": [\"order_id\"], \"table\": \"public.orders\", \"references\": [\"id\"]}"))));
        Map<?, ?> schema = (Map<?, ?>) catalog.get("schema");
        assertEquals("17.2", schema.get("postgres"));
        assertEquals(List.of("V1__orders.sql"), schema.get("migrations"));
        assertEquals(List.of("orders", "order_lines"), schema.get("tables"));

        Map<?, ?> order = named(catalog.get("entities"), "name", "Order");
        Map<?, ?> created = named(order.get("columns"), "component", "createdAt");
        assertEquals("timestamp with time zone", created.get("sqlType"));
        assertEquals(false, created.get("nullable"));
        assertEquals("now()", created.get("default"));
        Map<?, ?> table = (Map<?, ?>) order.get("snapshot");
        assertEquals(List.of("id"), table.get("primaryKey"));
        Map<?, ?> in = only(table.get("referencedBy"));
        assertEquals("order_lines", in.get("table"));
        assertEquals("order_id", in.get("column"));
        assertEquals(3, ((List<?>) table.get("indexes")).size(), "the undeclared one is listed too");
        Map<?, ?> line = (Map<?, ?>) named(catalog.get("entities"), "name", "Line").get("snapshot");
        assertEquals("orders", only(line.get("references")).get("target"));
    }

    @Test
    void anAppWithoutRepositoriesWritesNoCatalog() {
        Compilation c = Compilation.compile("shop.Hello", """
            package shop;

            public record Hello(String text) {
            }
            """);
        c.assertSucceeded();
        assertThrows(UncheckedIOException.class, () -> c.resource(DataCatalog.FILE));
    }

    @Test
    void shortTypesDropPackages() {
        assertEquals("List<Order>", RepositoryGenerator.shortType("java.util.List<shop.Order>"));
        assertEquals("Map<String, List<Line>>", RepositoryGenerator.shortType("java.util.Map<java.lang.String,java.util.List<shop.x.Line>>")
            .replace(",", ", "));
        assertEquals("long", RepositoryGenerator.shortType("long"));
    }

    // ------------------------------------------------------------------ the snapshot

    private static String column(String name, String type, boolean nullable, String defaultValue) {
        return """
            {"name": "%s", "type": "%s", "enum": false, "nullable": %s, "default": %s, "identity": false, "generated": false}"""
            .formatted(name, type, nullable, defaultValue == null ? "null" : "\"" + defaultValue + "\"");
    }

    private static String index(String name, String column, boolean unique) {
        return """
            {"name": "%s", "columns": ["%s"], "descending": [false], "unique": %s, "method": "btree", "where": null}"""
            .formatted(name, column, unique);
    }

    private static String table(String name, List<String> columns, List<String> indexes, String... foreignKeys) {
        return """
            {"schema": "public", "name": "%s", "columns": [%s], "primaryKey": ["id"], "unique": [], "foreignKeys": [%s], "indexes": [%s]}"""
            .formatted(name, String.join(", ", columns), String.join(", ", foreignKeys), String.join(", ", indexes));
    }

    private static List<String> snapshot(String... tables) {
        String migration = "create table orders (id uuid primary key);\n";
        try {
            Path root = Files.createTempDirectory("marlin-catalog-test");
            Path migrations = Files.createDirectories(root.resolve("db/migration"));
            Files.writeString(migrations.resolve("V1__orders.sql"), migration);
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(migration.getBytes(StandardCharsets.UTF_8)));
            Path schema = root.resolve("schema.json");
            Files.writeString(schema, """
                {"version": 1, "postgres": "17.2", "migrations": [{"file": "V1__orders.sql", "sha256": "%s"}],
                 "enums": {}, "tables": [%s], "queries": []}
                """.formatted(sha, String.join(", ", tables)));
            return List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations);
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
