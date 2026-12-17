package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code @Permission(rule = ...)}, {@code @RoleCatalog} and {@code @PermissionCatalog}, and every build error they add. */
class RulesAndCatalogsTest {

    private static final String IMPORTS = """
        package shop;

        import static dev.blackmarlin.annotations.Match.ALL;
        import static dev.blackmarlin.annotations.Match.ANY;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.access.Principal;
        import dev.blackmarlin.core.access.Rule;
        import dev.blackmarlin.core.http.Context;
        import java.util.UUID;
        """;

    private static final String OWNS_ORDER = IMPORTS + """
        public final class OwnsOrder implements Rule<UUID> {
            private final Orders orders;
            public OwnsOrder(Orders orders) { this.orders = orders; }
            public boolean allows(Principal caller, UUID id) { return orders.owner(id).equals(caller.subject()); }
        }
        """;

    private static final String ORDERS = IMPORTS + """
        public class Orders {
            public Orders() {}
            public String owner(UUID id) { return "ada"; }
        }
        """;

    /** An app with {@code Orders} and {@code OwnsOrder} as providers and a controller {@code Api} with the given body. */
    private static Compilation api(String body, String... extra) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS
            + "@Module(controllers = Api.class, providers = {Orders.class, OwnsOrder.class}) public final class AppModule {}");
        sources.put("shop.Orders", ORDERS);
        sources.put("shop.OwnsOrder", OWNS_ORDER);
        sources.put("shop.Api", IMPORTS + "@Controller(\"/orders\")\npublic class Api {\n    public Api() {}\n" + body + "\n}");
        for (int i = 0; i + 1 < extra.length; i += 2) {
            sources.put(extra[i], IMPORTS + extra[i + 1]);
        }
        return Compilation.compile(sources);
    }

    @Test
    void aRuleReadsTheParameterOfItsTypeAfterBinding() {
        Compilation compilation = api("""
            @Get("/{id}") @Permission(rule = OwnsOrder.class)
            public String get(@Param UUID id, @Query("expand") String expand) { return ""; }
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("// GET /orders/{id} -> Api.get (rule OwnsOrder)"), wiring);
        assertTrue(wiring.contains("List.of(app.access(dev.blackmarlin.core.access.AccessRule.authenticated()))"), wiring);
        assertTrue(wiring.contains("""
                        var id = ctx.pathParam("id", java.util.UUID.class);
                        var expand = ctx.query("expand", java.lang.String.class);
                        var caller = dev.blackmarlin.core.access.Principal.current(ctx).orElseThrow();
                        if (!(ownsOrder.allows(caller, id))) {
                            throw dev.blackmarlin.core.access.AccessCheck.denied("rule OwnsOrder");
                        }
                        var result = api.get(id, expand);
            """), wiring);
        String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"rules\":[\"shop.OwnsOrder\"],\"roleGroups\":[]"), metadata);
        assertTrue(metadata.contains("\"summary\":\"rule OwnsOrder\""), metadata);
        assertTrue(metadata.contains("\"catalog\": {\"roles\": null, \"permissions\": null}"), metadata);
    }

    @Test
    void withMatchAnyAPermissionCanStandInForTheRule() {
        Compilation compilation = api("""
            @Get("/{id}") @Permission(value = "orders:read-any", rule = OwnsOrder.class, match = ANY)
            public String get(@Param UUID id) { return ""; }
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        // The permission is checked with the rule, not before binding, or its absence would be a 403.
        assertFalse(wiring.contains("anyPermission"), wiring);
        assertTrue(wiring.contains("if (!(caller.hasPermission(\"orders:read-any\")\n"
            + "                || ownsOrder.allows(caller, id))) {"), wiring);
        assertTrue(wiring.contains("denied(\"permission orders:read-any or rule OwnsOrder\")"), wiring);
    }

    @Test
    void withMatchAllThePermissionIsCheckedFirst() {
        Compilation compilation = api("""
            @Delete("/{id}") @Permission(value = "orders:delete", rule = OwnsOrder.class, match = ALL)
            public void delete(@Param UUID id) {}
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("AccessRule.authenticated().allPermissions(\"orders:delete\")"), wiring);
        assertTrue(wiring.contains("if (!(ownsOrder.allows(caller, id))) {"), wiring);
        assertTrue(wiring.contains("(permission orders:delete and rule OwnsOrder)"), wiring);
    }

    @Test
    void mixingNamesAndRulesNeedsAnExplicitMatch() {
        api("""
            @Get("/{id}") @Permission(value = "orders:read-any", rule = OwnsOrder.class)
            public String get(@Param UUID id) { return ""; }
            """).assertError("@Permission on Api.get mixes permissions and rules without saying how they combine",
            "Add match = ALL (the caller needs both) or match = ANY (either is enough).");
    }

    @Test
    void aRuleWithAPublicConstructorNeedsNoProvider() {
        Compilation compilation = api("""
            @Get("/{id}") @Permission(rule = Weekdays.class)
            public String get(@Param UUID id) { return ""; }
            """, "shop.Weekdays", """
            public final class Weekdays implements Rule<Context> {
                public boolean allows(Principal caller, Context ctx) { return true; }
            }
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("private static final shop.Weekdays WEEKDAYS = new shop.Weekdays();"), wiring);
        assertTrue(wiring.contains("if (!(WEEKDAYS.allows(caller, ctx))) {"), wiring);
    }

    @Test
    void aRuleThatNeedsInjectionMustBeProvided() {
        api("""
            @Get("/{id}") @Permission(rule = Owner.class) public String get(@Param UUID id) { return ""; }
            """, "shop.Owner", """
            public final class Owner implements Rule<UUID> {
                public Owner(Orders orders) {}
                public boolean allows(Principal caller, UUID id) { return true; }
            }
            """).assertError("Owner needs a public no-argument constructor, or add it to providers so it can be injected.");
    }

    @Test
    void aRuleMustImplementRuleWithANamedType() {
        api("""
            @Get("/{id}") @Permission(rule = Orders.class) public String get(@Param UUID id) { return ""; }
            """).assertError("Orders is a rule in @Permission on Api.get but doesn't implement Rule<T>",
            "such as Rule<UUID>");
        api("""
            @Get("/{id}") @Permission(rule = Anything.class) public String get(@Param UUID id) { return ""; }
            """, "shop.Anything", """
            public class Anything<T> implements Rule<T> {
                public Anything() {}
                public boolean allows(Principal caller, T value) { return true; }
            }
            """).assertError("Anything implements Rule<T>, so the build can't tell which parameter of Api.get it reads");
    }

    @Test
    void theRuleNeedsAParameterOfItsType() {
        api("""
            @Get("/{id}") @Permission(rule = OwnsOrder.class) public String get(@Param String id) { return ""; }
            """).assertError("OwnsOrder reads a java.util.UUID, but Api.get has no parameter of that type",
            "such as `@Param UUID id`, or change the rule's type.");
    }

    @Test
    void severalCandidatesNeedParam() {
        String twoIds = """
            @Get("/{id}/lines/{lineId}") @Permission(rule = OwnsOrder.class%s)
            public String line(@Param UUID id, @Param UUID lineId) { return ""; }
            """;
        api(twoIds.formatted("")).assertError("OwnsOrder reads a java.util.UUID, and Api.line has several: id, lineId",
            "Say which with @Permission(param = \"id\", ...).");

        Compilation chosen = api(twoIds.formatted(", param = \"id\""));
        chosen.assertSucceeded();
        assertTrue(chosen.generatedSource("shop.AppModule_Wiring").contains("ownsOrder.allows(caller, id)"));

        api(twoIds.formatted(", param = \"orderId\"")).assertError(
            "@Permission(param = \"orderId\") on Api.line names no parameter. Parameters: [id, lineId].");
        api("""
            @Get("/{id}") @Permission(rule = OwnsOrder.class, param = "id") public String get(@Param String id) { return ""; }
            """).assertError("@Permission(param = \"id\") on Api.get is a java.lang.String, but OwnsOrder reads a java.util.UUID");
        api("""
            @Get("/{id}") @Permission(value = "orders:read", param = "id") public String get(@Param UUID id) { return ""; }
            """).assertError("@Permission(param = \"id\") on Api.get has no rule to give it to");
    }

    @Test
    void aCatalogMakesUnknownNamesABuildError() {
        String catalogs = """
            @PermissionCatalog
            public final class AppPermissions {
                public static final String ORDERS_READ = "orders:read";
                public static final String ORDERS_REFUND = "orders:refund";
            }
            """;
        api("""
            @Post("/{id}/refund") @Permission("orders:refnud") public void refund(@Param UUID id) {}
            """, "shop.AppPermissions", catalogs).assertError(
            "@Permission on Api.refund names \"orders:refnud\", which isn't in AppPermissions. Did you mean \"orders:refund\"?",
            "Fix the name, or add it to AppPermissions.");

        api("""
            @Get @Roles("ADMN") public String list() { return ""; }
            """, "shop.AppRoles", """
            @RoleCatalog
            public final class AppRoles {
                public static final String ADMIN = "ADMIN";
            }
            """).assertError("@Roles on Api.list names \"ADMN\", which isn't in AppRoles. Did you mean \"ADMIN\"?");

        Compilation known = api("""
            @Post("/{id}/refund") @Permission(AppPermissions.ORDERS_REFUND) @Roles("ANYONE") public void refund(@Param UUID id) {}
            """, "shop.AppPermissions", catalogs);
        known.assertSucceeded();
        // Roles have no catalog here, so any role name is accepted.
        assertTrue(known.resource("META-INF/marlin/marlin-metadata.json")
            .contains("\"catalog\": {\"roles\": null, \"permissions\": [\"orders:read\",\"orders:refund\"]}"));
    }

    @Test
    void aCatalogNeedsConstants() {
        api("@Get @Public public String list() { return \"\"; }", "shop.AppRoles", """
            @RoleCatalog
            public final class AppRoles {
                public static String admin = "ADMIN";
            }
            """).assertError("@RoleCatalog class AppRoles has no names. Add constants such as"
            + " `public static final String ADMIN = \"ADMIN\";`.");
        api("@Get @Public public String list() { return \"\"; }", "shop.AppRoles", """
            @RoleCatalog
            public interface AppRoles {}
            """).assertError("@RoleCatalog goes on a class of String constants");
    }
}
