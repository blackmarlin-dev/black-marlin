package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Admin classes (ADR 0098): the screen and wiring they generate, and every mistake the build catches. */
class AdminClassesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.admin.Admin;
        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.access.*;
        import dev.blackmarlin.core.config.Config;
        import dev.blackmarlin.core.json.Mask;
        import dev.blackmarlin.data.*;
        import dev.blackmarlin.data.Json;
        import java.math.BigDecimal;
        import java.time.Instant;
        import java.util.*;
        """;

    private static final String ORDER = """
        @Table("order_lines")
        public record Order(
            @Id UUID id,
            String number,
            @Mask(style = Mask.Style.EMAIL, unless = "customers.read-pii") String customerEmail,
            Status status,
            BigDecimal total,
            boolean paid,
            List<String> tags,
            @Json Address shipTo,
            @TenantId String tenantId,
            @CreatedAt Instant createdAt) {

            public enum Status { NEW, PAID, SHIPPED }

            public record Address(String street, String city) {
            }
        }
        """;

    private static final String DATA_MODULE = """
        @Module(providers = Orders.class, exports = Orders.class)
        public final class DataModule {
            @Provides
            static Db db(Config config) {
                return Db.builder().fromConfig(config, "db").build();
            }

            @Provides
            static Tenants tenants() {
                return Tenants.fromClaim("tenant");
            }
        }
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.Order", IMPORTS + ORDER);
        sources.put("shop.Orders", IMPORTS + "@Repository public interface Orders extends CrudRepository<Order, UUID> {}");
        sources.put("shop.DataModule", IMPORTS + DATA_MODULE);
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** OrderAdmin with {@code annotations}, listed in an AdminModule that imports DataModule. */
    private static Compilation admin(String annotations) {
        return compile("OrderAdmin", annotations + "\npublic class OrderAdmin {}",
            "AdminModule", "@Module(imports = DataModule.class, controllers = OrderAdmin.class) public final class AdminModule {}");
    }

    @Test
    void anAdminClassGetsAScreenAndTwoRoutes() {
        Compilation c = admin("@Admin(entity = Order.class, list = {\"number\", \"status\", \"total\"},"
            + " search = {\"number\", \"customerEmail\"}) @Roles({\"admin\", \"support\"})");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AdminModule_Wiring");
        assertTrue(wiring.contains("// GET /admin/api/order_lines and /admin/api/order_lines/{id} -> OrderAdmin (roles admin"
            + " or support)\n"), wiring);
        assertTrue(wiring.contains("var orderAdminScreen = dev.blackmarlin.admin.AdminScreens.of(app).add("
            + "shop.OrderAdmin_Screen.of(c.get(shop.Orders.class)),\n"
            + "            app.access(dev.blackmarlin.core.access.AccessRule.authenticated().anyRole(\"admin\", \"support\")));"),
            wiring);
        assertTrue(wiring.contains("app.route(HttpMethod.GET, \"/admin/api/order_lines\", java.util.List.of("
            + "orderAdminScreen.access()), orderAdminScreen::list, \"shop.OrderAdmin#list\");"), wiring);
        assertTrue(wiring.contains("app.route(HttpMethod.GET, \"/admin/api/order_lines/{id}\", java.util.List.of("
            + "orderAdminScreen.access()), orderAdminScreen::detail, \"shop.OrderAdmin#detail\");"), wiring);

        String screen = c.generatedSource("shop.OrderAdmin_Screen");
        assertTrue(screen.contains("import dev.blackmarlin.admin.AdminField;\nimport dev.blackmarlin.admin.AdminField.Kind;\n"
            + "import dev.blackmarlin.admin.AdminScreen;\nimport dev.blackmarlin.core.json.Mask;\n"
            + "import dev.blackmarlin.data.CrudRepository;\nimport java.util.UUID;\n"), screen);
        assertTrue(screen.contains("public static AdminScreen<Order, UUID> of(CrudRepository<Order, UUID> repository) {\n"
            + "        return AdminScreen.<Order, UUID>builder(\"order_lines\", \"Order lines\", repository,\n"
            + "                UUID::fromString, Order::id)"), screen);
        assertTrue(screen.contains(".field(AdminField.<Order>of(\"id\", Kind.ID, Order::id)\n"
            + "                .label(\"ID\").sortBy(Order_.id))"), screen);
        assertTrue(screen.contains(".label(\"Number\").searchBy(Order_.number))"), screen);
        assertTrue(screen.contains(".label(\"Customer email\").searchBy(Order_.customerEmail)\n"
            + "                .masked(Mask.Style.EMAIL, 0, 0, \"customers.read-pii\"))"), screen);
        assertTrue(screen.contains("Kind.ENUM, Order::status)\n                .label(\"Status\")"
            + ".filterBy(Order_.status).options(Order.Status.values()))"), screen);
        assertTrue(screen.contains("Kind.BOOLEAN, Order::paid)\n                .label(\"Paid\").sortBy(Order_.paid)"
            + ".filterBy(Order_.paid))"), screen);
        assertTrue(screen.contains("Kind.JSON, Order::tags)"), screen);
        assertTrue(screen.contains("Kind.JSON, Order::shipTo)"), screen);
        assertTrue(!screen.contains("tenantId"), "the tenant column isn't shown:\n" + screen);
        assertTrue(screen.contains(".list(\"number\", \"status\", \"total\")\n            .sort(\"createdAt\", true)"), screen);
    }

    @Test
    void aSecondFactorAppliesAndTheListDefaults() {
        Compilation c = admin("@Admin(entity = Order.class, label = \"Orders\") @Roles(\"admin\")"
            + " @SecondFactor(within = \"PT10M\")");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AdminModule_Wiring");
        assertTrue(wiring.contains("AccessRule.authenticated().anyRole(\"admin\").withSecondFactor("
            + "java.time.Duration.parse(\"PT10M\"))"), wiring);
        String screen = c.generatedSource("shop.OrderAdmin_Screen");
        assertTrue(screen.contains("builder(\"order_lines\", \"Orders\", repository,"), screen);
        assertTrue(screen.contains(".list(\"id\", \"number\", \"customerEmail\", \"status\", \"total\", \"paid\")"), screen);
    }

    @Test
    void anEncryptedComponentIsAlwaysStars() {
        Compilation c = compile(
            "Customer", """
                @Table("customers")
                public record Customer(@Id long id, String name, @Encrypt String taxId) {}
                """,
            "Customers", "@Repository public interface Customers extends CrudRepository<Customer, Long> {}",
            "CustomerAdmin", "@Admin(entity = Customer.class) @Roles(\"admin\") public class CustomerAdmin {}",
            "DataModule", "@Module(providers = Customers.class, exports = Customers.class) public final class DataModule {"
                + " @Provides static Db db(Config config) { return Db.builder().fromConfig(config, \"db\").build(); } }",
            "Orders", "public interface Orders {}",
            "Order", "public record Order() {}",
            "AdminModule", "@Module(imports = DataModule.class, controllers = CustomerAdmin.class)"
                + " public final class AdminModule {}");
        c.assertSucceeded();
        String screen = c.generatedSource("shop.CustomerAdmin_Screen");
        assertTrue(screen.contains("AdminScreen<Customer, Long> of(CrudRepository<Customer, Long> repository)"), screen);
        assertTrue(screen.contains("Long::valueOf, Customer::id"), screen);
        assertTrue(screen.contains(".label(\"Tax ID\").encrypted())"), screen);
        assertTrue(screen.contains(".list(\"id\", \"name\")\n            .sort(\"id\", false)"), screen);
        assertTrue(c.generatedSource("shop.AdminModule_Wiring").contains("shop.CustomerAdmin_Screen.of(c.get(shop.Customers.class))"));
    }

    @Test
    void anAdminClassWithoutARuleFailsTheBuild() {
        admin("@Admin(entity = Order.class)").assertError("OrderAdmin doesn't say which staff may open it, and admin"
            + " screens are denied by default. Add @Roles(\"admin\") or @Permission(...) to OrderAdmin.");
        admin("@Admin(entity = Order.class) @Public").assertError("OrderAdmin is @Public, but it shows stored rows, so staff"
            + " must sign in. Replace @Public with @Roles(\"admin\") or @Permission(...).");
    }

    @Test
    void aRuleThatNeedsARouteFailsTheBuild() {
        String rule = "public final class Weekdays implements Rule<Object> {"
            + " public boolean allows(Principal p, Object o) { return true; } }";
        compile("Weekdays", rule, "OrderAdmin", "@Admin(entity = Order.class) @Permission(rule = Weekdays.class)"
                + " public class OrderAdmin {}",
            "AdminModule", "@Module(imports = DataModule.class, controllers = OrderAdmin.class) public final class AdminModule {}")
            .assertError("@Permission(rule = ...) on OrderAdmin needs a route's parameters, and an admin screen has none"
                + " to give it. Name roles or permissions instead, such as @Permission(\"orders.read\").");
    }

    @Test
    void namesThatArentComponentsFailTheBuild() {
        admin("@Admin(entity = Order.class, list = {\"numbr\"}) @Roles(\"admin\")").assertError("@Admin on OrderAdmin lists \"numbr\", which"
            + " isn't a component of Order. Use one of: id, number, customerEmail, status, total, paid, tags, shipTo,"
            + " createdAt.");
        admin("@Admin(entity = Order.class, list = {\"tenantId\"}) @Roles(\"admin\")").assertError("@Admin on OrderAdmin lists \"tenantId\","
            + " which is Order's tenant or deleted-at column; the admin scopes by those and doesn't show them. Remove it"
            + " from list.");
        admin("@Admin(entity = Order.class, list = {\"number\", \"number\"}) @Roles(\"admin\")").assertError("@Admin on OrderAdmin lists"
            + " \"number\" twice. Keep one.");
    }

    @Test
    void searchingWhatIsntTextFailsTheBuild() {
        admin("@Admin(entity = Order.class, search = {\"total\"}) @Roles(\"admin\")").assertError("@Admin on OrderAdmin searches \"total\","
            + " but search matches text and Order.total is a BigDecimal. Search text columns, such as number,"
            + " customerEmail.");
        admin("@Admin(entity = Order.class, search = {\"email\"}) @Roles(\"admin\")").assertError("@Admin on OrderAdmin searches \"email\","
            + " which isn't a component of Order. Search text columns, such as number, customerEmail.");
    }

    @Test
    void anEntityWithoutARepositoryInReachFailsTheBuild() {
        compile("OrderAdmin", "@Admin(entity = Order.class) @Roles(\"admin\") public class OrderAdmin {}",
            "AdminModule", "@Module(controllers = OrderAdmin.class) public final class AdminModule {}")
            .assertError("OrderAdmin shows Order, but AdminModule has no repository of Order to read it through. Add its"
                + " @Repository to AdminModule's providers, or import the module that exports it.");
    }

    @Test
    void anAdminClassInTheWrongPlaceFailsTheBuild() {
        compile("OrderAdmin", "@Admin(entity = Order.class) @Roles(\"admin\") public class OrderAdmin {}",
            "AdminModule", "@Module(imports = DataModule.class, providers = OrderAdmin.class) public final class AdminModule {}")
            .assertError("OrderAdmin is @Admin, so it goes in controllers, not providers.");
        admin("@Admin(entity = Order.class) @Roles(\"admin\") @Controller(\"/orders\")").assertError("OrderAdmin is @Admin and also serves"
            + " requests of its own. Describe the admin screen in a class of its own, listed in controllers.");
        compile("OrderAdmin", "@Admin(entity = Order.class) @Roles(\"admin\") public class OrderAdmin {}")
            .assertWarning("OrderAdmin is @Admin but no @Module lists it in controllers, so staff won't see its screen.");
    }

    @Test
    void anEntityThatIsntARecordFailsTheBuild() {
        admin("@Admin(entity = String.class) @Roles(\"admin\")").assertError("@Admin(entity = ...) on OrderAdmin isn't a record. Name the"
            + " record a repository reads, such as @Admin(entity = Order.class).");
    }

    /** A section over a moderation queue, with what its constructor asks for. */
    private static final String SECTION_BODY = """
        public class FlaggedPostsAdmin implements dev.blackmarlin.admin.AdminSection {
            private final Moderation moderation;

            public FlaggedPostsAdmin(Moderation moderation) {
                this.moderation = moderation;
            }

            public List<dev.blackmarlin.admin.AdminScreen.Column> columns() {
                return List.of();
            }

            public Page list(Query query) {
                return new Page(List.of(), null);
            }

            public Optional<Item> find(Principal caller, String id) {
                return Optional.empty();
            }
        }
        """;

    private static Compilation section(String annotations, String body) {
        return compile("Moderation", "public class Moderation {}",
            "FlaggedPostsAdmin", annotations + "\n" + body,
            "AdminModule", "@Module(providers = Moderation.class, controllers = FlaggedPostsAdmin.class)"
                + " public final class AdminModule {}");
    }

    @Test
    void aSectionIsBuiltLikeAControllerAndGetsThreeRoutes() {
        Compilation c = section("@Admin @Roles(\"moderator\")", SECTION_BODY);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AdminModule_Wiring");
        assertTrue(wiring.contains("// GET /admin/api/flagged-posts, /admin/api/flagged-posts/{id} and POST"
            + " /admin/api/flagged-posts/{id}/{action} -> FlaggedPostsAdmin (role moderator)\n"), wiring);
        assertTrue(wiring.contains("new shop.FlaggedPostsAdmin("), "built with its constructor:\n" + wiring);
        assertTrue(wiring.contains("dev.blackmarlin.admin.AdminScreens.of(app).add(new dev.blackmarlin.admin.AdminSectionScreen("
            + "\"flagged-posts\", \"Flagged posts\", "), wiring);
        assertTrue(wiring.contains("app.route(HttpMethod.POST, \"/admin/api/flagged-posts/{id}/{action}\", java.util.List.of("
            + "flaggedPostsAdminScreen.access()), flaggedPostsAdminScreen::act, \"shop.FlaggedPostsAdmin#act\");"), wiring);
        assertTrue(wiring.contains("flaggedPostsAdminScreen::list") && wiring.contains("flaggedPostsAdminScreen::detail"), wiring);

        Compilation labelled = section("@Admin(label = \"Reported posts\") @Roles(\"moderator\")", SECTION_BODY);
        labelled.assertSucceeded();
        assertTrue(labelled.generatedSource("shop.AdminModule_Wiring").contains("\"flagged-posts\", \"Reported posts\", "));
    }

    @Test
    void aSectionThatGivesNoRowsFailsTheBuild() {
        section("@Admin @Roles(\"moderator\")", "public class FlaggedPostsAdmin {}").assertError("@Admin on FlaggedPostsAdmin"
            + " names no entity, so FlaggedPostsAdmin must give the rows itself. Name the record it shows, such as"
            + " @Admin(entity = Order.class), or implement AdminSection.");
    }

    @Test
    void entityColumnsOnASectionFailTheBuild() {
        section("@Admin(list = {\"title\"}, search = {\"title\"}) @Roles(\"moderator\")", SECTION_BODY)
            .assertError("@Admin(list = ...) on FlaggedPostsAdmin names an entity's components, but FlaggedPostsAdmin is an"
                + " AdminSection, whose columns() and searchable() say what the list shows. Remove list.");
    }

    @Test
    void aSectionThatAlsoNamesAnEntityFailsTheBuild() {
        compile("OrderAdmin", "@Admin(entity = Order.class) @Roles(\"admin\")\n" + SECTION_BODY.replace("FlaggedPostsAdmin",
                "OrderAdmin").replace("Moderation moderation", "Orders orders").replace("this.moderation = moderation",
                "this.orders = orders").replace("private final Orders orders;", "private final Orders orders;"),
            "AdminModule", "@Module(imports = DataModule.class, controllers = OrderAdmin.class) public final class AdminModule {}")
            .assertError("OrderAdmin implements AdminSection, which gives its own rows, and also names entity = Order. Remove"
                + " entity to keep the section, or stop implementing AdminSection to show Order's table.");
    }

    @Test
    void aSectionWithoutARuleFailsTheBuild() {
        section("@Admin", SECTION_BODY).assertError("FlaggedPostsAdmin doesn't say which staff may open it, and admin screens"
            + " are denied by default. Add @Roles(\"admin\") or @Permission(...) to FlaggedPostsAdmin.");
    }

    @Test
    void labelsReadAsWords() {
        assertEquals("created at", AdminClasses.words("createdAt"));
        assertEquals("ID", AdminClasses.words("id"));
        assertEquals("customer ID", AdminClasses.words("customerId"));
        assertEquals("callback URL", AdminClasses.words("callbackURL"));
        assertEquals("Order lines", AdminClasses.humanize("order lines"));
    }
}
