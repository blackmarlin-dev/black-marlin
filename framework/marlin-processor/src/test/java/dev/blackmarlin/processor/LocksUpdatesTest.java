package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Row locks, update(), subqueries and exists (ADR 0085, phase 3): what's generated and what fails the build. */
class LocksUpdatesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.time.Instant;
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
            public record Order(@Id UUID id, UUID customerId, String status, long total, @Version long version,
                                @UpdatedAt Instant updatedAt) {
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
            }
            """);
        sources.put("shop.Search", IMPORTS + search);
        return sources;
    }

    @Test
    void locksUpdatesSubqueriesAndExistsCompile() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static List<Order> next(Orders orders) {
                    return orders.select().where(Order_.status.eq("NEW")).forUpdate().skipLocked().limit(10).list();
                }

                static long ship(Orders orders) {
                    return orders.update().set(Order_.status, "SHIPPED").where(Order_.status.eq("PAID")).execute();
                }

                static List<Order> nigerian(Orders orders, Customers customers) {
                    return orders.select()
                        .where(Order_.customerId.in(customers.select(Customer_.id)
                            .join(Customer_.orders)
                            .where(Customer_.country.eq("NG").and(Customer_.orders.status.eq("PAID")))))
                        .list();
                }

                static List<Customer> buyers(Customers customers) {
                    return customers.select().where(Customer_.orders.exists(Order_.status.eq("PAID"))).list();
                }
            }
            """));
        c.assertSucceeded();
        String impl = c.generatedSource("shop.Orders_Impl");
        assertTrue(impl.contains("return new dev.blackmarlin.data.Update<>(select(), new dev.blackmarlin.data.Update.Audit("
            + "\"version\", \"updated_at\",\n            null, null));"), impl);
    }

    @Test
    void lockUpdateAndExistsMistakesFailTheBuild() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static void mistakes(Orders orders, Customers customers) {
                    orders.select().forUpdate().count();
                    orders.select().skipLocked().list();
                    orders.select().forUpdate().forShare().list();
                    orders.update().where(Order_.status.eq("PAID")).execute();
                    orders.update().set(Order_.status, "SHIPPED").execute();
                    orders.update().set(Order_.customer.name, "Ada").all().execute();
                    orders.update().set(Order_.version, 2L).all().execute();
                    orders.update().setNull(Order_.total).all().execute();
                    orders.update().set(Order_.status, "A").set(Order_.status, "B").all().execute();
                    customers.select().where(Customer_.orders.exists(Order_.customer.country.eq("NG"))).list();
                    orders.select()
                        .where(Order_.customerId.in(customers.select(Customer_.id).where(Customer_.orders.status.eq("PAID"))))
                        .list();
                }

                static void leftToTheRuntime(Orders orders) {
                    var update = orders.update();
                    update.execute();
                }
            }
            """));
        c.assertError("count() can't lock rows: Postgres locks the rows a select returns. Remove forUpdate(), or lock the"
            + " rows with list() first.");
        c.assertError("skipLocked() goes after forUpdate(), forNoKeyUpdate() or forShare().");
        c.assertError("forShare() after forUpdate(): a select takes one lock. Keep one.");
        c.assertError("update() sets nothing. Add set(...) or setNull(...).");
        c.assertError("update() without where(...) would change every Order. Add a condition, or call all() to change every"
            + " row.");
        c.assertError("set(Order_.customer.name, ...) changes another table. Update customer through its own repository.");
        c.assertError("version is the @Version of Order, which update() doesn't set. Leave it out: update() keeps it"
            + " current.");
        c.assertError("Order.total is long, which can't be null. Give it a value with set(...).");
        c.assertError("status is set twice on this update. Set it once.");
        c.assertError("Customer_.orders.exists(...) takes a condition on the related table's own columns, not"
            + " Order_.customer.country. Write that query with @Query.");
        c.assertError("Customer_.orders.status needs .join(Customer_.orders) or .leftJoin(Customer_.orders) on this select.");
        assertEquals(11, c.errors().size(), "a chain from a variable is left to the runtime: " + c.errors());
    }
}
