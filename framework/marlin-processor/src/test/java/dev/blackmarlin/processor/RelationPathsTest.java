package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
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

/** Relation paths in the metamodel (ADR 0085): found from shapes, foreign keys or names, and typed to the root. */
class RelationPathsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.util.*;
        """;

    private static Map<String, String> sources(String ordersBody, String... more) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Customer", IMPORTS + """
            @Table("customers")
            public record Customer(@Id UUID id, String name, String country) {
            }
            """);
        sources.put("shop.Order", IMPORTS + """
            @Table("orders")
            public record Order(@Id UUID id, UUID customerId, String status, long total) {
            }
            """);
        sources.put("shop.Customers", IMPORTS + """
            @Repository
            public interface Customers extends CrudRepository<Customer, UUID> {
            }
            """);
        sources.put("shop.Orders", IMPORTS + """
            @Repository
            public interface Orders extends CrudRepository<Order, UUID> {
            %s
            }
            """.formatted(ordersBody));
        for (int i = 0; i < more.length; i += 2) {
            sources.put(more[i], IMPORTS + more[i + 1]);
        }
        return sources;
    }

    @Test
    void withoutASnapshotANameSuchAsCustomerIdIsAPath() {
        Compilation c = Compilation.compile(sources("", "shop.Search", """
            public class Search {
                static List<Order> nigerian(Orders orders) {
                    return orders.select()
                        .join(Order_.customer)
                        .where(Order_.customer.country.eq("NG").and(Order_.total.gt(100L)))
                        .orderBy(Order_.customer.name.asc())
                        .list();
                }

                static List<Customer> buyers(Customers customers) {
                    return customers.select().join(Customer_.orders).where(Customer_.orders.status.eq("PAID")).list();
                }
            }
            """));
        c.assertSucceeded();
        String order = c.generatedSource("shop.Order_");
        assertTrue(order.contains("public static final CustomerPath customer = new CustomerPath();"), order);
        assertTrue(order.contains("public static final class CustomerPath extends dev.blackmarlin.data.Relation<shop.Order,"
            + " shop.Customer> {"), order);
        assertTrue(order.contains("public final dev.blackmarlin.data.TextProperty<shop.Order> country =\n"
            + "            text(\"country\", \"country\", \"text\");"), order);
        assertTrue(order.contains("super(\"Order_\", \"customer\", \"customers\", \"customer_id\", \"id\", true,"), order);
        String customer = c.generatedSource("shop.Customer_");
        assertTrue(customer.contains("public static final OrdersPath orders = new OrdersPath();"), customer);
        assertTrue(customer.contains("super(\"Customer_\", \"orders\", \"orders\", \"id\", \"customer_id\", false,"), customer);
    }

    @Test
    void aConditionOnAnotherEntityDoesntCompile() {
        Compilation c = Compilation.compile(sources("", "shop.Search", """
            public class Search {
                static List<Order> wrong(Orders orders) {
                    return orders.select().where(Customer_.country.eq("NG")).list();
                }
            }
            """));
        c.assertError("incompatible types");
    }

    @Test
    void aPathWithoutItsJoinFailsTheBuild() {
        Compilation c = Compilation.compile(sources("", "shop.Search", """
            public class Search {
                static List<Order> unjoined(Orders orders) {
                    return orders.select()
                        .where(Order_.total.gt(100L).and(Order_.customer.country.eq("NG")))
                        .list();
                }

                static long ordered(Orders orders) {
                    return orders.select().join(Order_.customer).orderBy(Order_.customer.name.asc()).count();
                }

                static List<Order> heldInAVariable(Orders orders) {
                    Condition<Order> nigerian = Order_.customer.country.eq("NG");
                    return orders.select().where(nigerian).list();
                }

                static List<Customer> nested(Customers customers) {
                    class Report {
                        List<Customer> run() {
                            return customers.select().orderBy(Customer_.orders.total.desc()).list();
                        }
                    }
                    return new Report().run();
                }
            }
            """));
        c.assertError("Order_.customer.country needs .join(Order_.customer) or .leftJoin(Order_.customer) on this select.");
        c.assertError("Customer_.orders.total needs .join(Customer_.orders) or .leftJoin(Customer_.orders) on this select.");
        assertTrue(c.errors().size() == 2, "a joined path and a condition in a variable pass: " + c.errors());
    }

    @Test
    void aResultShapeNamesItsPathsAfterItsComponents() {
        Compilation c = Compilation.compile(sources("""
                record Placed(Order order, @Via("customer_id") Customer buyer) {
                }
            """));
        c.assertSucceeded();
        String order = c.generatedSource("shop.Order_");
        assertTrue(order.contains("public static final BuyerPath buyer = new BuyerPath();"), order);
        assertTrue(order.contains("public static final CustomerPath customer = new CustomerPath();"),
            "the name still gives customer: " + order);
        String impl = c.generatedSource("shop.Orders_Impl");
        assertTrue(impl.contains("if (shape == shop.Orders.Placed.class) {"), "into(Placed.class) loads it: " + impl);
        assertTrue(impl.contains("return new dev.blackmarlin.data.Select<>(db, TABLE, null, null, this::shape);"), impl);
    }

    @Test
    void theSnapshotsForeignKeysArePathsAndNamesWithoutOneArent() {
        Compilation c = Compilation.compile(sources("", "shop.Note", """
            @Table("notes")
            public record Note(@Id UUID id, UUID orderId, UUID writerId, String text) {
            }
            """, "shop.Notes", """
            @Repository
            public interface Notes extends CrudRepository<Note, UUID> {
            }
            """), snapshot(
                table("customers", List.of(column("id", "uuid"), column("name", "text"), column("country", "text")), List.of()),
                table("orders", List.of(column("id", "uuid"), column("customer_id", "uuid"), column("status", "text"),
                    column("total", "bigint")), List.of(fk("customer_id", "customers"))),
                table("notes", List.of(column("id", "uuid"), column("order_id", "uuid"), column("writer_id", "uuid"),
                    column("text", "text")), List.of(fk("order_id", "orders"), fk("writer_id", "customers")))));
        c.assertSucceeded();
        String note = c.generatedSource("shop.Note_");
        assertTrue(note.contains("public static final OrderPath order = new OrderPath();"), note);
        assertTrue(note.contains("public static final WriterPath writer = new WriterPath();"),
            "writer_id references customers, so the key names it: " + note);
        String order = c.generatedSource("shop.Order_");
        assertTrue(order.contains("public static final NotesPath notes = new NotesPath();"), order);
        String customer = c.generatedSource("shop.Customer_");
        assertTrue(customer.contains("public static final NotesPath notes = new NotesPath();"), customer);
        assertFalse(order.contains("WriterPath"), order);
    }

    // ------------------------------------------------------------------ the snapshot

    private static String column(String name, String type) {
        return """
            {"name": "%s", "type": "%s", "enum": false, "nullable": false, "default": null, "identity": false, "generated": false}"""
            .formatted(name, type);
    }

    private static String fk(String column, String table) {
        return """
            {"name": "%s_fkey", "columns": ["%s"], "table": "public.%s", "references": ["id"]}"""
            .formatted(column, column, table);
    }

    private static String table(String name, List<String> columns, List<String> foreignKeys) {
        return """
            {"schema": "public", "name": "%s", "columns": [%s], "primaryKey": ["id"], "unique": [], "foreignKeys": [%s]}"""
            .formatted(name, String.join(", ", columns), String.join(", ", foreignKeys));
    }

    private static final String MIGRATION = "create table orders (id uuid primary key);\n";

    private static List<String> snapshot(String... tables) {
        try {
            Path root = Files.createTempDirectory("marlin-paths-test");
            Path migrations = Files.createDirectories(root.resolve("src/main/resources/db/migration"));
            Files.writeString(migrations.resolve("V1__orders.sql"), MIGRATION);
            Path schema = Files.createDirectories(root.resolve("db")).resolve("schema.json");
            Files.writeString(schema, """
                {"version": 1, "postgres": "17.2", "migrations": [{"file": "V1__orders.sql", "sha256": "%s"}],
                 "enums": {}, "tables": [%s], "queries": []}
                """.formatted(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(MIGRATION.getBytes(StandardCharsets.UTF_8))), String.join(", ", tables)));
            return List.of("-Amarlin.schema=" + schema, "-Amarlin.migrations=" + migrations);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
