package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** @Repository interfaces: the generated implementation and every build error the checks add. */
class RepositoriesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Json;
        import dev.blackmarlin.data.Query;
        import java.math.BigDecimal;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String ORDER = """
        @Table("orders")
        public record Order(
            @Id UUID id,
            String customerEmail,
            Status status,
            BigDecimal total,
            List<String> tags,
            @Json Address shipTo,
            @Version long version,
            @CreatedAt Instant createdAt,
            @UpdatedAt Instant updatedAt) {

            public enum Status { NEW, PAID, SHIPPED }

            public record Address(String street, String city) {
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

    /** A module providing Db and the repository {@code Orders} with {@code body}, over {@link #ORDER}. */
    private static Compilation orders(String body, String... extra) {
        String[] base = {
            "AppModule", """
                @Module(providers = Orders.class)
                public final class AppModule {
                    @Provides
                    static Db db(Config config) {
                        return Db.builder().fromConfig(config, "db").build();
                    }
                }
                """,
            "Order", ORDER,
            "Orders", "@Repository\npublic interface Orders extends CrudRepository<Order, UUID> {\n" + body + "\n}",
        };
        String[] all = new String[base.length + extra.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(extra, 0, all, base.length, extra.length);
        return compile(all);
    }

    @Nested
    class Generated {

        private final Compilation compilation = orders("""
                List<Order> findByStatus(Order.Status status);
                Optional<Order> findFirstByCustomerEmailIgnoreCaseOrderByCreatedAtDesc(String email);
                List<Order> findTop10ByStatusInAndTotalGreaterThanOrderByTotalDesc(List<Order.Status> statuses, BigDecimal min);
                Page<Order> findByStatus(Order.Status status, PageRequest page);
                List<Order> findByCustomerEmailContaining(String part, Sort sort);
                List<Summary> findByCustomerEmail(String email);
                long countByStatus(Order.Status status);
                boolean existsByCustomerEmail(String email);
                long deleteByStatusAndCreatedAtBefore(Order.Status status, Instant before);

                @Query("status = :status and total >= :min order by created_at desc")
                List<Order> recent(Order.Status status, BigDecimal min);

                @Query("status = :status")
                Page<Order> byStatus(Order.Status status, PageRequest page);

                @Query("select status, count(*) as orders from orders group by status order by status")
                List<StatusCount> countsByStatus();

                @Query("select sum(total) from orders where status = :status")
                Optional<BigDecimal> totalFor(Order.Status status);

                @Query("update orders set status = 'SHIPPED' where id = any(:ids) and status = 'PAID'")
                int ship(List<UUID> ids);

                record Summary(UUID id, Order.Status status, BigDecimal total) {
                }

                record StatusCount(Order.Status status, long orders) {
                }
                """);

        @Test
        void compiles() {
            compilation.assertSucceeded();
        }

        @Test
        void generatesTypedProperties() {
            String meta = compilation.generatedSource("shop.Order_");
            assertTrue(meta.contains("public final class Order_ {"), meta);
            assertTrue(meta.contains("public static final dev.blackmarlin.data.Property<shop.Order, shop.Order.Status> status =\n"
                + "        new dev.blackmarlin.data.Property<>(\"status\", \"status\", \"text\", shop.Order::status,"
                + " shop.Order.Status::valueOf,\n"
                + "            (row, c) -> dev.blackmarlin.data.Columns.enumValue(row, c, shop.Order.Status::valueOf));"), meta);
            assertTrue(meta.contains("public static final dev.blackmarlin.data.TextProperty<shop.Order> customerEmail"), meta);
            assertTrue(meta.contains("dev.blackmarlin.data.NumberProperty<shop.Order, java.lang.Long, java.math.BigDecimal,"
                + " java.math.BigDecimal> version"), "numbers sum and average: " + meta);
            assertFalse(meta.contains(" tags ") || meta.contains(" shipTo "), "lists and JSON can't be compared: " + meta);
            String impl = compilation.generatedSource("shop.Orders_Impl");
            assertTrue(impl.contains("new dev.blackmarlin.data.TableModel<>(\"Order\", \"orders\""), impl);
            assertTrue(impl.contains("return new dev.blackmarlin.data.Select<>(db, TABLE, null);"), impl);
        }

        @Test
        void wiresTheImplementation() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("new shop.Orders_Impl("), wiring);
        }

        @Test
        void keepsTheSqlReadable() {
            String source = compilation.generatedSource("shop.Orders_Impl");
            assertTrue(source.contains("public final class Orders_Impl implements shop.Orders {"), source);
            assertTrue(source.contains("\"select id, customer_email, status, total, tags, ship_to, version, created_at, updated_at"
                + " from orders where id = ?\""), source);
            assertTrue(source.contains("\"insert into orders (id, customer_email, status, total, tags, ship_to, version, created_at,"
                + " updated_at) values (?, ?, ?, ?, ?, ?, ?, now(), now()) returning"), source);
            // A row that brings its own creation time binds it; no null is ever bound for it.
            assertTrue(source.contains("INSERT_CREATED_AT =\n        \"insert into orders (id, customer_email, status, total, tags, ship_to,"
                + " version, created_at, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?, now()) returning"), source);
            assertTrue(source.contains("if (row.createdAt() != null) {"), source);
            assertFalse(source.contains("coalesce("), source);
            assertTrue(source.contains("set customer_email = ?, status = ?, total = ?, tags = ?, ship_to = ?,"
                + " updated_at = now(), version = version + 1 where id = ? and version = ? returning"), source);
            assertTrue(source.contains("where lower(customer_email) = lower(?) order by created_at desc limit 1"), source);
            assertTrue(source.contains("where status = any(?) and total > ? order by total desc limit 10"), source);
            assertTrue(source.contains("where status = ? and total >= ? order by created_at desc"), source);
            assertTrue(source.contains("\"select id, status, total from orders where customer_email = ?\""), source);
            assertTrue(source.contains("dev.blackmarlin.data.Repositories.like(part, true, true)"), source);
            assertTrue(source.contains("where id = any(?) and status = 'PAID'"), source);
            assertTrue(source.contains("static shop.Orders.StatusCount mapStatusCount(java.sql.ResultSet row)"), source);
            assertTrue(source.contains("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")"), source);
            assertFalse(source.contains("tenants"), source);
        }
    }

    @Nested
    class Tenancy {

        private static final String NOTE = """
            @Table("notes")
            public record Note(@Id UUID id, @TenantId String tenantId, String title) {
            }
            """;

        private static Compilation notes(String body, boolean provideTenants) {
            return compile(
                "AppModule", "@Module(providers = Notes.class)\npublic final class AppModule {\n"
                    + "    @Provides static Db db(Config config) { return Db.builder().fromConfig(config, \"db\").build(); }\n"
                    + (provideTenants ? "    @Provides static Tenants tenants() { return Tenants.fromClaim(\"tenant\"); }\n" : "")
                    + "}",
                "Note", NOTE,
                "Notes", "@Repository\npublic interface Notes extends CrudRepository<Note, UUID> {\n" + body + "\n}");
        }

        @Test
        void everyQueryFiltersByTenant() {
            Compilation compilation = notes("""
                List<Note> findByTitle(String title);

                @Query("title = :a or title = :b")
                List<Note> either(String a, String b);

                @Query("title like :pattern")
                List<Note> matching(String pattern);

                @Query("select * from notes where tenant_id = :tenant and title like 'a%'")
                List<Note> startingWithA();

                @Query(value = "select * from notes where title = :title", acrossTenants = true)
                List<Note> everywhere(String title);
                """, true);
            compilation.assertSucceeded();
            String source = compilation.generatedSource("shop.Notes_Impl");
            assertTrue(source.contains("\"select id, tenant_id, title from notes where id = ? and tenant_id = ?\""), source);
            assertTrue(source.contains("\"select id, tenant_id, title from notes where id = ?\""), source);
            assertTrue(source.contains("where title = ? and tenant_id = ?"), source);
            assertTrue(source.contains("where (title = ? or title = ?) and tenant_id = ?"), source);
            assertTrue(source.contains("where (title like ?) and tenant_id = ?"), source);
            assertTrue(source.contains("on conflict (id) do update set title = excluded.title where existing.tenant_id"
                + " = excluded.tenant_id"), source);
            assertTrue(source.contains("tenants.acrossTenants"), source);
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("new shop.Notes_Impl("), wiring);
            assertTrue(wiring.contains("Tenants"), wiring);
        }

        @Test
        void needsATenantsProvider() {
            notes("", false).assertError("Notes reads a @TenantId entity, so it needs Tenants",
                "Tenants.fromClaim(\"tenant\")");
        }

        @Test
        void fullSqlMustFilterByTenant() {
            notes("@Query(\"select * from notes where title = :title\")\nList<Note> titled(String title);", true)
                .assertError("@Query on titled doesn't filter by tenant", "tenant_id = :tenant", "acrossTenants = true");
        }
    }

    // ------------------------------------------------------------------ errors

    @Test
    void repositoryMustBeAnInterface() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", ORDER,
            "Orders", "@Repository public class Orders {}")
            .assertError("@Repository goes on an interface", "Make Orders an interface");
    }

    @Test
    void repositoryMustExtendCrudRepository() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Orders", "@Repository public interface Orders {}")
            .assertError("Orders has @Repository but doesn't extend CrudRepository<Entity, Id>");
    }

    @Test
    void entityMustBeATableRecord() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "public record Order(@Id UUID id) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("which must be a record with @Table", "Add @Table to Order");
    }

    @Test
    void entityNeedsAnId() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "@Table(\"orders\") public record Order(UUID id) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("Order has no @Id", "@Id UUID id");
    }

    @Test
    void idTypeMustMatch() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "@Table(\"orders\") public record Order(@Id long id) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("but Order's @Id id is Long", "Use CrudRepository<Order, Long>");
    }

    @Test
    void unsupportedComponentTypesNameTheFix() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "@Table(\"orders\") public record Order(@Id UUID id, Map<String, String> extra) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("Order.extra is a java.util.Map<java.lang.String,java.lang.String>", "mark it @Json");
    }

    @Test
    void jsonComponentsCanBeListsAndMaps() {
        // A jsonb column read as free-form JSON or a list of records, as `marlin g entity` writes for
        // `json` fields and `--from-table` writes for jsonb columns.
        entity("@Table(\"orders\") public record Order(@Id UUID id, @Json Map<String, Object> extra,"
                + " @Json List<Line> lines) { public record Line(String sku, int quantity) {} }")
            .assertSucceeded();
    }

    @Test
    void versionMustBeANumber() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "@Table(\"orders\") public record Order(@Id UUID id, @Version String version) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("Order.version is @Version, so it must be an int or long");
    }

    @Test
    void duplicateColumnsAreAnError() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "@Table(\"orders\") public record Order(@Id UUID id, String name, @Column(\"name\") String label) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("Order maps two components to column name");
    }

    @Test
    void unknownPropertiesSuggestTheClosest() {
        orders("List<Order> findByStatuss(Order.Status status);")
            .assertError("findByStatuss refers to 'statuss', which isn't a component of Order (did you mean status?)");
    }

    @Test
    void unknownMethodNamesNameTheFix() {
        orders("List<Order> recentOrders();")
            .assertError("recentOrders isn't a query", "add @Query with SQL");
    }

    @Test
    void parameterTypesMustMatch() {
        orders("List<Order> findByStatus(String status);")
            .assertError("findByStatus compares status (Status) with parameter status (String)");
    }

    @Test
    void parameterCountMustMatch() {
        orders("List<Order> findByStatus(Order.Status status, String extra);")
            .assertError("findByStatus has 2 parameters, but its name uses 1", "Remove extra");
        orders("List<Order> findByStatusAndTotal(Order.Status status);")
            .assertError("findByStatusAndTotal needs a parameter for total");
    }

    @Test
    void returnTypesMustFit() {
        orders("String findByStatus(Order.Status status);")
            .assertError("findByStatus returns java.lang.String. Return List<Order>");
        orders("String countByStatus(Order.Status status);")
            .assertError("countByStatus counts rows, so it returns long");
        orders("Page<Order> findByStatus(Order.Status status);")
            .assertError("findByStatus returns a Page, so it needs a PageRequest parameter last");
    }

    @Test
    void projectionsTakeComponentsByName() {
        orders("List<Brief> findByStatus(Order.Status status);\nrecord Brief(UUID id, String nickname) {}")
            .assertError("Brief, whose component nickname isn't a component of Order");
    }

    @Test
    void queryParametersMustMatch() {
        orders("@Query(\"status = :state\")\nList<Order> byStatus(Order.Status status);")
            .assertError("@Query on byStatus uses :state, but byStatus has no parameter state");
        orders("@Query(\"status = 'NEW'\")\nList<Order> fresh(Order.Status status);")
            .assertError("Parameter status of fresh isn't used in its @Query");
    }

    @Test
    void queryCastsAndLiteralsAreNotParameters() {
        orders("@Query(\"created_at > :since::timestamptz and customer_email <> ':nobody'\")\nList<Order> since(Instant since);")
            .assertSucceeded();
    }

    @Test
    void shorthandRejectsWhere() {
        orders("@Query(\"where status = :status\")\nList<Order> byStatus(Order.Status status);")
            .assertError("starts with WHERE. Write only the condition");
    }

    @Test
    void fullSqlTakesNoPageRequest() {
        orders("@Query(\"select * from orders\")\nList<Order> all(PageRequest page);")
            .assertError("which only works with the short @Query form");
    }

    @Test
    void modifyingQueriesReturnCounts() {
        orders("@Query(\"delete from orders where status = 'NEW'\")\nList<Order> purge();")
            .assertError("purge changes rows, so it returns int or long");
    }

    @Test
    void queryOnADefaultMethodIsAnError() {
        orders("@Query(\"status = 'NEW'\")\ndefault List<Order> fresh() { return List.of(); }")
            .assertError("@Query on fresh does nothing: it has a body");
    }

    @Test
    void repositoriesGoInProviders() {
        compile(
            "AppModule", "@Module(controllers = Orders.class) public final class AppModule {}",
            "Order", ORDER,
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("Orders is a @Repository, so it goes in providers, not controllers");
    }

    @Test
    void repositoriesNeedADb() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", ORDER,
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}")
            .assertError("Orders is a @Repository, so it needs a Db", "marlin add postgres");
    }

    @Test
    void otherProvidersThatNeedADbAreNotCalledRepositories() {
        compile(
            "AppModule", "@Module(providers = RolesSeeder.class) public final class AppModule {}",
            "RolesSeeder", "public class RolesSeeder implements Seeder { public RolesSeeder(Db db) {} public void seed() {} }")
            .assertError("RolesSeeder needs a Db, but AppModule doesn't provide one", "marlin add postgres");
    }

    @Test
    void unlistedRepositoriesAreAWarning() {
        Compilation compilation = compile(
            "AppModule", "@Module public final class AppModule {}",
            "Order", ORDER,
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}");
        compilation.assertSucceeded();
        compilation.assertWarning("Orders is a @Repository but no @Module lists it in providers");
    }

    @Test
    void appsWithoutModulesStillGetTheImplementation() {
        Compilation compilation = compile(
            "Order", ORDER,
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}",
            "Use", "public class Use { Orders orders(Db db) { return new Orders_Impl(db); } }");
        compilation.assertSucceeded();
        assertTrue(compilation.warnings().stream().noneMatch(w -> w.contains("no @Module lists it")), compilation.warnings()::toString);
    }

    @Test
    void unlistedRepositoriesAreStillChecked() {
        compile(
            "Order", ORDER,
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {\n"
                + "    List<Order> findByColour(String colour);\n}")
            .assertError("findByColour refers to 'colour', which isn't a component of Order");
    }
    // ------------------------------------------------------------------ smaller checks, one build each

    private static Compilation entity(String record) {
        return compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {\n"
                + "    @Provides static Db db(Config config) { return Db.builder().fromConfig(config, \"db\").build(); }\n}",
            "Order", record,
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, UUID> {}");
    }

    @Test
    void entityChecks() {
        entity("@Table(\"order list\") public record Order(@Id UUID id) {}")
            .assertError("@Table(\"order list\") isn't a table name");
        entity("@Table(\"orders\") public record Order(@Id UUID id, @Id UUID other) {}")
            .assertError("Order has 2 @Id components (id, other). Keep one.");
        entity("@Table(\"orders\") public record Order(@Id UUID id, @CreatedAt long created) {}")
            .assertError("Order.created is set by the database clock, so it must be an Instant or OffsetDateTime");
        entity("@Table(\"orders\") public record Order(@Id UUID id, @TenantId Instant tenant) {}")
            .assertError("Order.tenant is @TenantId, so it must be a String, UUID or Long");
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", "@Table(\"orders\") public record Order(@Id List<String> id) {}",
            "Orders", "@Repository public interface Orders extends CrudRepository<Order, List<String>> {}")
            .assertError("Order.id is the @Id, so it must be a UUID, a number or a String");
    }

    @Test
    void nestedEntitiesGetFlatPropertyClassNames() {
        Compilation compilation = compile(
            "AppModule", "@Module(providers = Shop.Orders.class) public final class AppModule {\n"
                + "    @Provides static Db db(Config config) { return Db.builder().fromConfig(config, \"db\").build(); }\n}",
            "Shop", """
                public final class Shop {
                    @Table("orders") public record Order(@Id UUID id, String name) {}
                    @Repository public interface Orders extends CrudRepository<Order, UUID> {}
                }
                """);
        compilation.assertSucceeded();
        assertTrue(compilation.generatedSource("shop.Shop_Order_").contains("shop.Shop.Order::name"));
        assertTrue(compilation.generatedSource("shop.Shop_Orders_Impl").contains("shop.Shop_Order_.id"));
    }

    @Test
    void repositoriesCantBeGeneric() {
        compile(
            "AppModule", "@Module(providers = Orders.class) public final class AppModule {}",
            "Order", ORDER,
            "Orders", "@Repository public interface Orders<T> extends CrudRepository<Order, UUID> {}")
            .assertError("Repository Orders can't have type parameters");
    }

    @Test
    void methodNameChecks() {
        orders("List<Order> findByTotalIgnoreCase(BigDecimal total);")
            .assertError("findByTotalIgnoreCase ignores case on total, which isn't a String");
        orders("List<Order> findByStatusIn(Order.Status status);")
            .assertError("findByStatusIn needs a List of Status for statusIn");
        orders("List<Order> findByStatusAnd(Order.Status status);")
            .assertError("findByStatusAnd ends with And. Add a condition after it.");
        orders("List<Order> findByStatusOrderByColour(Order.Status status);")
            .assertError("findByStatusOrderByColour orders by 'colour', which isn't a component of Order");
        orders("List<Order> findByStatusOrderByTotal(Order.Status status, Sort sort);")
            .assertError("has both OrderBy in its name and a Sort parameter");
        orders("List<Order> findTop5ByStatus(Order.Status status, PageRequest page);")
            .assertError("findTop5ByStatus has both Top5 and a PageRequest");
        orders("Optional<Order> findTop5ByStatus(Order.Status status);")
            .assertError("findTop5ByStatus returns one row, so use First, not Top5");
        orders("Optional<Order> findByStatus(Order.Status status, PageRequest page);")
            .assertError("findByStatus returns one row, so it can't take a PageRequest");
        orders("String existsByStatus(Order.Status status);")
            .assertError("existsByStatus checks whether rows exist, so it returns boolean");
        orders("String deleteByStatus(Order.Status status);")
            .assertError("deleteByStatus deletes rows, so it returns long");
        orders("long countByStatusOrderByTotal(Order.Status status);")
            .assertError("countByStatusOrderByTotal returns a single value, so ordering");
    }

    @Test
    void queryChecks() {
        orders("@Query(\"\")\nList<Order> nothing();")
            .assertError("@Query on nothing is empty");
        orders("@Query(\"status = 'NEW' order by total\")\nList<Order> fresh(Sort sort);")
            .assertError("fresh has ORDER BY in its @Query and a Sort parameter");
        orders("@Query(\"status = 'NEW'\")\nPage<Order> fresh();")
            .assertError("fresh returns a Page, so it needs a PageRequest parameter last");
        orders("@Query(\"select tags from orders\")\nList<List<String>> allTags();")
            .assertError("allTags returns java.util.List<java.util.List<java.lang.String>>. A @Query returns List, Optional or one value");
        orders("@Query(\"select id, extra from orders\")\nList<Odd> odd();\nrecord Odd(UUID id, Map<String, String> extra) {}")
            .assertError("Odd.extra is a java.util.Map<java.lang.String,java.lang.String>");
    }

    @Test
    void insertableAndUpdatableLeaveColumnsOutOfTheSql() {
        String order = ORDER.replace("String customerEmail,", "@Column(updatable = false) String customerEmail,")
            .replace("BigDecimal total,", "@Column(insertable = false, updatable = false) BigDecimal total,");
        Compilation c = compile("AppModule", """
                @Module(providers = Orders.class)
                public final class AppModule {
                    @Provides
                    static Db db(Config config) {
                        return Db.builder().fromConfig(config, "db").build();
                    }
                }
                """, "Order", order, "Orders", "@Repository\npublic interface Orders extends CrudRepository<Order, UUID> {\n}");
        c.assertSucceeded();
        String source = c.generatedSource("shop.Orders_Impl");
        assertTrue(source.contains("\"insert into orders (id, customer_email, status, tags, ship_to, version, created_at,"
            + " updated_at) values ("), source);
        assertTrue(source.contains("set status = ?, tags = ?, ship_to = ?, updated_at = now()"), source);
        assertTrue(source.contains("select id, customer_email, status, total, tags"), "reads still read it: " + source);
    }
}
