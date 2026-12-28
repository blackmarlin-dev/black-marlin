package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** select(Record.class), columns, aggregates and groupBy (ADR 0085, phase 2): what's generated and what fails the build. */
class ProjectionsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.math.BigDecimal;
        import java.util.*;
        """;

    private static Map<String, String> sources(String search) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Customer", IMPORTS + """
            @Table("customers")
            public record Customer(@Id UUID id, String name, String country) {
            }
            """);
        sources.put("shop.Order", IMPORTS + """
            @Table("orders")
            public record Order(@Id UUID id, UUID customerId, String status, long total, int items) {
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
                record OrderTotal(UUID id, long total) {
                }

                record CustomerSpend(UUID customerId, long orders, BigDecimal spent) {
                }

                record ByStatus(String status) {
                }

                record Typo(UUID id, long totl) {
                }

                record WrongType(UUID id, int total) {
                }

                record Counted(UUID customerId, int orders) {
                }

                record Spend(UUID customerId, String status, BigDecimal spent) {
                }

                record Placed(Order order, @Via("customer_id") Customer buyer) {
                }
            }
            """);
        sources.put("shop.Outside", IMPORTS + """
            public record Outside(UUID id) {
            }
            """);
        sources.put("shop.Search", IMPORTS + search);
        return sources;
    }

    @Test
    void aRecordInTheRepositoryIsReadByNameOrByColumns() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static List<Orders.OrderTotal> totals(Orders orders) {
                    return orders.select(Orders.OrderTotal.class).where(Order_.status.eq("PAID")).list();
                }

                static List<Orders.CustomerSpend> spend(Orders orders) {
                    return orders.select(Orders.CustomerSpend.class)
                        .columns(Order_.customerId, Order_.id.count(), Order_.total.sum())
                        .groupBy(Order_.customerId)
                        .having(Order_.total.sum().gt(new BigDecimal("100")))
                        .orderBy(Order_.total.sum().desc())
                        .list();
                }

                static List<Orders.ByStatus> statuses(Orders orders) {
                    return orders.select(Orders.ByStatus.class).groupBy(Order_.status).list();
                }

                static Optional<BigDecimal> revenue(Orders orders) {
                    return orders.select().where(Order_.status.eq("PAID")).aggregate(Order_.total.sum());
                }

                static Optional<Long> items(Orders orders) {
                    return orders.select().aggregate(Order_.items.sum());
                }

                static Optional<BigDecimal> average(Orders orders) {
                    return orders.select().aggregate(Order_.items.avg());
                }

                static Optional<String> lastStatus(Orders orders) {
                    return orders.select().aggregate(Order_.status.max());
                }
            }
            """));
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Orders_Impl");
        assertTrue(impl.contains("static shop.Orders.OrderTotal mapOrderTotal(java.sql.ResultSet row)"), impl);
        assertTrue(impl.contains("return new dev.blackmarlin.data.Projection.Shape<>(\"OrderTotal\", java.util.List.of(\"id\","
            + " \"total\"),\n                java.util.List.of(\"id\", \"total\"), java.util.List.of(\"id\", \"total\"),\n"
            + "                null, row -> type.cast(mapOrderTotal(row)));"), impl);
        assertTrue(impl.contains("\"CustomerSpend.orders isn't a component of Order"), "needs columns: " + impl);
        assertTrue(impl.contains("throw new IllegalArgumentException(\"Placed is a result shape of Orders: load it with"
            + " select().into(Placed.class).\");"), impl);
        assertTrue(impl.contains("public <P extends java.lang.Record> dev.blackmarlin.data.Projection<shop.Order, P>"
            + " select(Class<P> type) {"), impl);
        String meta = c.generatedSource("shop.Order_");
        assertTrue(meta.contains("public static final dev.blackmarlin.data.NumberProperty<shop.Order, java.lang.Integer,"
            + " java.lang.Long, java.math.BigDecimal> items ="), meta);
    }

    @Test
    void aggregatesHaveTheTypesPostgresReturns() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static Optional<Long> revenue(Orders orders) {
                    return orders.select().aggregate(Order_.total.sum());
                }
            }
            """));
        c.assertError("incompatible types");
    }

    @Test
    void projectionMistakesFailTheBuild() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static void mistakes(Orders orders) {
                    orders.select(Outside.class).list();
                    orders.select(Orders.Placed.class).list();
                    orders.select(Orders.Typo.class).list();
                    orders.select(Orders.WrongType.class).first();
                    orders.select(Orders.CustomerSpend.class).columns(Order_.customerId, Order_.id.count()).list();
                    orders.select(Orders.Counted.class).columns(Order_.customerId, Order_.id.count())
                        .groupBy(Order_.customerId).list();
                    orders.select(Orders.Spend.class).columns(Order_.customerId, Order_.status, Order_.total.sum())
                        .groupBy(Order_.customerId).list();
                    orders.select(Orders.ByStatus.class).groupBy(Order_.customerId).count();
                    orders.select().where(Order_.total.sum().gt(BigDecimal.ONE)).list();
                    orders.select().orderBy(Order_.total.sum().desc()).list();
                }

                static void leftToTheRuntime(Orders orders) {
                    var typo = orders.select(Orders.Typo.class);
                    typo.list();
                }
            }
            """));
        c.assertError("Outside isn't declared in Orders. Declare the record in Orders, so Black Marlin writes its row mapper.");
        c.assertError("Placed is a result shape of Orders: load it with select().into(Placed.class).");
        c.assertError("Typo.totl isn't a component of Order (did you mean total?). Rename it after one of Order's components,"
            + " or give each component's value with columns(...).");
        c.assertError("WrongType.total is int, but Order.total is long. Make it long, or give each component's value with"
            + " columns(...).");
        c.assertError("columns(...) gives 2 values, but CustomerSpend has 3 components (customerId, orders, spent). Give one"
            + " per component, in order.");
        c.assertError("Counted.orders is int, but columns(...) gives it Order_.id.count(), which is Long. Make the component"
            + " long.");
        c.assertError("Spend.status isn't grouped or aggregated. Add its column to groupBy(...), or aggregate it, such as"
            + " with max().");
        c.assertError("ByStatus.status isn't grouped or aggregated.");
        c.assertError("where(...) can't compare total.sum(): where filters rows before they're grouped. Compare it in"
            + " having(...), on a select(Record.class) with groupBy(...).");
        c.assertError("Can't order by total.sum() here: an aggregate orders groups. Use select(Record.class) with"
            + " groupBy(...), or order by a property.");
        assertEquals(10, c.errors().size(), "a chain from a variable is left to the runtime: " + c.errors());
    }
}
