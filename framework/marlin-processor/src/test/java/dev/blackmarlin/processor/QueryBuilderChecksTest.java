package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** createQueryBuilder chains (ADR 0086, phase 3): what compiles and what fails the build. */
class QueryBuilderChecksTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.data.*;
        import java.math.BigDecimal;
        import java.time.Instant;
        import java.util.*;
        """;

    private static Map<String, String> sources(String search) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Customer", IMPORTS + """
            @Table("customers")
            public record Customer(@Id UUID id, String name, String country, @DeletedAt Instant deletedAt) {
            }
            """);
        sources.put("shop.Order", IMPORTS + """
            @Table("orders")
            public record Order(@Id UUID id, UUID customerId, String status, BigDecimal total, @Version long version) {
            }
            """);
        sources.put("shop.Customers", IMPORTS + """
            @Repository
            public interface Customers extends CrudRepository<Customer, UUID> {
                record CustomerOrders(Customer customer, @Via("customer_id") List<Order> orders) {
                }

                record CountryCount(String country, long customers) {
                }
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
    void chainsWithTypeOrmSyntaxCompile() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static final String PAID = "order.status = :status";

                static List<Order> paid(Orders orders, BigDecimal min, List<UUID> ids) {
                    return orders.createQueryBuilder("order")
                        .where(PAID, Map.of("status", "PAID"))
                        .andWhere("order.total >= :min", Map.of("min", min))
                        .andWhere(new Brackets(qb -> qb
                            .where("order.id in (:...ids)", Map.of("ids", ids))
                            .orWhere("lower(order.status) like :s")))
                        .setParameter("s", "p%")
                        .orderBy("order.total", "DESC")
                        .skip(5)
                        .take(10)
                        .getMany();
                }

                static List<Customers.CustomerOrders> shelves(Customers customers) {
                    return customers.createQueryBuilder("customer")
                        .leftJoinAndSelect("customer.orders", "order")
                        .where("order.total > :min", Map.of("min", 5))
                        .getMany(Customers.CustomerOrders.class);
                }

                static List<Customers.CountryCount> counts(Customers customers) {
                    return customers.createQueryBuilder("customer")
                        .select("customer.country")
                        .addSelect("COUNT(customer.id)", "customers")
                        .groupBy("customer.country")
                        .having("COUNT(customer.id) > :one", Map.of("one", 1))
                        .orderBy("customers", "DESC")
                        .getMany(Customers.CountryCount.class);
                }

                static long ship(Orders orders) {
                    return orders.createQueryBuilder("order")
                        .update(Order.class)
                        .set(Map.of("status", "SHIPPED"))
                        .where("status = :paid", Map.of("paid", "PAID"))
                        .execute();
                }

                static long restore(Customers customers, UUID id) {
                    return customers.createQueryBuilder("customer").restore().where("id = :id", Map.of("id", id)).execute();
                }

                static List<Order> later(Orders orders, Map<String, Object> filters) {
                    var qb = orders.createQueryBuilder("order");
                    qb.where("order.status = :status");
                    return qb.setParameters(filters).getMany();
                }
            }
            """));
        c.assertSucceeded();
    }

    @Test
    void mistakesInTheStringsFailTheBuild() {
        Compilation c = Compilation.compile(sources("""
            public class Search {
                static void mistakes(Orders orders, Customers customers, String field, UUID id) {
                    orders.createQueryBuilder("order").where("order.status = '" + field + "'").getMany();
                    orders.createQueryBuilder("order").where("order.stauts = :s", Map.of("s", "PAID")).getMany();
                    orders.createQueryBuilder("order").where("order.status = :status").getMany();
                    orders.createQueryBuilder("order").where("order.status = :s", Map.of("s", "A", "t", "B")).getMany();
                    orders.createQueryBuilder("order").where("order.id = :id", Map.of("id", "abc")).getMany();
                    orders.createQueryBuilder("order").where("order.id in (:ids)", Map.of("ids", List.of(id))).getMany();
                    orders.createQueryBuilder("order").where("order.status = 'A'; drop table orders").getMany();
                    orders.createQueryBuilder("order").where("o.total > 1").getMany();
                    orders.createQueryBuilder("order").where("status = 'A'").getMany();
                    orders.createQueryBuilder("order").innerJoin("order.customr", "c").getMany();
                    orders.createQueryBuilder("order").orderBy("order.total", "DOWN").getMany();
                    orders.createQueryBuilder("order").setLock("pessimistic_writ").getMany();
                    customers.createQueryBuilder("customer").leftJoinAndSelect("customer.orders", "order").getMany();
                    orders.createQueryBuilder("order").select("order.status").getMany();
                    orders.createQueryBuilder("order").select("SUM(order.total)").getRawMany();
                    orders.createQueryBuilder("order").select("order.status").addSelect("order.total")
                        .groupBy("order.status").getRawMany();
                    customers.createQueryBuilder("customer").select("customer.country").addSelect("COUNT(customer.id)", "n")
                        .groupBy("customer.country").getMany(Customers.CountryCount.class);
                    orders.createQueryBuilder("order").update().set(Map.of("status", "NEW")).execute();
                    orders.createQueryBuilder("order").update().set(Map.of("version", 2L)).where("id = :id", Map.of("id", id))
                        .execute();
                    orders.createQueryBuilder("order").softDelete().where("id = :id", Map.of("id", id)).execute();
                    orders.createQueryBuilder("order").withDeleted().getMany();
                }
            }
            """));
        c.assertError("where() takes a constant string, so the build can check it and no value can change the SQL. Put"
            + " values in parameters: .where(\"user.name = :name\", Map.of(\"name\", name)).");
        c.assertError("where(\"order.stauts = :s\"): order.stauts isn't a property of Order. Did you mean order.status?");
        c.assertError("where(\"order.status = :status\") uses :status, but it has no value. Pass Map.of(\"status\", ...) or"
            + " setParameter(\"status\", ...).");
        c.assertError("where(\"order.status = :s\") passes \"t\", but no :t uses it. Remove it, or use it in the"
            + " condition.");
        c.assertError("where(\"order.id = :id\") gives :id a String, but order.id holds UUID. Pass a UUID.");
        c.assertError("where(\"order.id in (:ids)\") gives :ids a collection. Write :...ids to send one value per item, as"
            + " in user.id in (:...ids).");
        c.assertError("where(\"order.status = 'A'; drop table orders\") can't hold ; or a comment: it's one expression,"
            + " with values in parameters.");
        c.assertError("where(\"o.total > 1\") uses o, which isn't an alias here (order). Join it first, as in"
            + " leftJoin(\"order.<relation>\", \"o\").");
        c.assertError("where(\"status = 'A'\"): status isn't alias.property. Write it with its alias, such as"
            + " order.status (aliases: order).");
        c.assertError("innerJoin(\"order.customr\", \"c\"): Order has no relation customr. Did you mean order.customer?"
            + " Its relations, from foreign keys: customer.");
        c.assertError("orderBy(\"order.total\", \"DOWN\") takes \"ASC\" or \"DESC\".");
        c.assertError("setLock(\"pessimistic_writ\") isn't a lock. Use \"pessimistic_write\", \"pessimistic_read\","
            + " \"for_no_key_update\" or \"for_key_share\".");
        c.assertError("leftJoinAndSelect loads customer.orders, but getMany() returns Customer, which has nowhere to put"
            + " them. Name a record: getMany(CustomerWithOrders.class), with a component named orders; or use leftJoin to"
            + " filter without loading.");
        c.assertError("getMany() returns whole Order rows, but addSelect(\"order.status\") picks values. Read them with"
            + " getRawMany(), or getMany(Record.class) with a record of them.");
        c.assertError("addSelect(\"SUM(order.total)\") needs a name for its value: addSelect(\"SUM(order.total)\","
            + " \"total\").");
        c.assertError("addSelect(\"order.total\") reads order.total, which isn't grouped or aggregated. Add"
            + " addGroupBy(\"order.total\"), or aggregate it, as in MAX(order.total).");
        c.assertError("CountryCount.customers has no selected value. Add addSelect(\"customer.customers\"), or name a value"
            + " after it: addSelect(\"...\", \"customers\").");
        c.assertError("addSelect(\"COUNT(customer.id)\", \"n\") isn't a component of CountryCount. Remove it, or name it"
            + " after one of country, customers.");
        c.assertError("update() without where(...) would change every Order. Add a condition; to change every row, use the"
            + " repository's update()...all().");
        c.assertError("version is the @Version of Order, which update() doesn't set. Leave it out: update() keeps it"
            + " current.");
        c.assertError("softDelete(): Order has no @DeletedAt component, so no row is marked deleted. Use delete(), or add"
            + " an Instant component with @DeletedAt.");
        c.assertError("Order has no @DeletedAt component, so there are no deleted rows to include. Remove withDeleted().");
        assertEquals(22, c.errors().size(), c.errors().toString());
    }
}
