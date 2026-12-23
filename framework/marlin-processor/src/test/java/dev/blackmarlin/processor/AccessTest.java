package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Deny by default: @Public, @Authenticated, @Roles and @Permission, and every build error they add. */
class AccessTest {

    private static final String IMPORTS = """
        package shop;

        import static dev.blackmarlin.annotations.Match.ALL;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.access.CurrentUser;
        import dev.blackmarlin.core.access.Principal;
        """;

    /** An app whose controller {@code Api} has the given annotations and body. */
    private static Compilation api(String controllerAnnotations, String body) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Api.class) public final class AppModule {}");
        sources.put("shop.Api", IMPORTS + controllerAnnotations + "\n@Controller(\"/api\")\npublic class Api {\n"
            + "    public Api() {}\n" + body + "\n}");
        return Compilation.compile(sources);
    }

    @Test
    void aRouteThatSaysNothingFailsTheBuild() {
        api("", "@Get(\"/orders\") public String list() { return \"\"; }")
            .assertError("GET /api/orders (Api.list) doesn't say who may call it, and routes are denied by default",
                "Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method or to Api,");
    }

    /** {@code @Authenticated} on the root module (ADR 0034), a feature module with {@code Api}, and {@code moreSources}. */
    private static Compilation withDefault(String rootAnnotations, String featureAnnotations, String controllerAnnotations,
                                           String body) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + rootAnnotations + "\n@Module(imports = OrdersModule.class) public final class AppModule {}");
        sources.put("shop.OrdersModule", IMPORTS + featureAnnotations + "\n@Module(controllers = Api.class) public final class OrdersModule {}");
        sources.put("shop.Api", IMPORTS + controllerAnnotations + "\n@Controller(\"/api\")\npublic class Api {\n"
            + "    public Api() {}\n" + body + "\n}");
        return Compilation.compile(sources);
    }

    @Test
    void authenticatedOnTheRootModuleIsTheDefaultForRoutesWithoutARule() {
        Compilation compilation = withDefault("@Authenticated", "", "", """
            @Get("/orders") public String list() { return ""; }
            @Get("/health") @Public public String health() { return ""; }
            @Delete("/orders/{id}") @Roles("ADMIN") public void delete(@Param String id) {}
            """);
        compilation.assertSucceeded();
        // The feature module's wiring holds its routes; the root's default reaches it through the import.
        String wiring = compilation.generatedSource("shop.OrdersModule_Wiring");
        assertTrue(wiring.contains("// GET /api/orders -> Api.list (signed in, the app default)"), wiring);
        assertTrue(wiring.contains("app.access(dev.blackmarlin.core.access.AccessRule.authenticated())"), wiring);
        assertTrue(wiring.contains("// GET /api/health -> Api.health (public)"), wiring);
        assertTrue(wiring.contains("// DELETE /api/orders/{id} -> Api.delete (role ADMIN)"), wiring);

        String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"from\":\"app default\",\"summary\":\"signed in\"}"), metadata);
        assertFalse(metadata.contains("\"from\":\"app default\",\"summary\":\"public\""), metadata);
    }

    @Test
    void aControllersRuleStillWinsOverTheDefault() {
        Compilation compilation = withDefault("@Authenticated", "", "@Roles(\"SUPPORT\")", "@Get public String list() { return \"\"; }");
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.OrdersModule_Wiring");
        assertTrue(wiring.contains("// GET /api -> Api.list (role SUPPORT)"), wiring);
    }

    @Test
    void theDefaultGoesOnTheRootModule() {
        withDefault("", "@Authenticated", "", "@Get public String list() { return \"\"; }")
            .assertError("@Authenticated on OrdersModule sets the app's default access rule, so it goes on the root module,"
                + " which nothing imports; AppModule imports OrdersModule. Move @Authenticated to the root module");
    }

    @Test
    void onlyAuthenticatedCanBeTheDefault() {
        withDefault("@Public", "", "@Authenticated", "@Get public String list() { return \"\"; }")
            .assertError("@Public on AppModule would be the app's default access rule, but only @Authenticated can be: a public"
                + " default would open every route that forgot its rule.");
        withDefault("@Roles(\"ADMIN\")", "", "@Authenticated", "@Get public String list() { return \"\"; }")
            .assertError("@Roles on AppModule would be the app's default access rule, but only @Authenticated can be: a default"
                + " role or permission hides which routes really need it.");
        withDefault("", "@Permission(\"orders:read\")", "@Authenticated", "@Get public String list() { return \"\"; }")
            .assertError("@Permission on OrdersModule would be the app's default access rule");
    }

    @Test
    void withoutTheDefaultAForgottenRuleStillFailsTheBuild() {
        withDefault("", "", "", "@Get public String list() { return \"\"; }")
            .assertError("GET /api (Api.list) doesn't say who may call it, and routes are denied by default",
                "or @Authenticated to the root module to make signed-in callers the app's default.");
    }

    @Test
    void publicAndARequirementOnOneElementClash() {
        api("", "@Get @Public @Roles(\"ADMIN\") public String list() { return \"\"; }")
            .assertError("Api.list is @Public and also requires a signed-in caller", "or remove it to require @Roles");
        api("@Public @Authenticated", "@Get public String list() { return \"\"; }")
            .assertError("Api is @Public and also requires a signed-in caller");
    }

    @Test
    void anEmptyListCanNeverPass() {
        api("", "@Get @Roles({}) public String list() { return \"\"; }")
            .assertError("@Roles({}) on Api.list names nothing, so no caller could pass", "or use @Authenticated");
        api("", "@Get @Permission({}) public String list() { return \"\"; }")
            .assertError("@Permission({}) on Api.list names nothing");
    }

    @Test
    void namesMustBeExact() {
        api("", "@Get @Permission({\"orders:read\", \" \"}) public String list() { return \"\"; }")
            .assertError("@Permission on Api.list has the name \" \". Names can't be blank");
        api("", "@Get @Roles(\"ADMIN \") public String list() { return \"\"; }")
            .assertError("@Roles on Api.list has the name \"ADMIN \"");
    }

    @Test
    void currentUserOnAPublicRouteIsAlways401() {
        api("@Public", "@Get(\"/me\") public String me(@CurrentUser Principal user) { return user.subject(); }")
            .assertError("@CurrentUser on Api.me is always 401: the route is @Public, so nobody is signed in",
                "Mark the route @Authenticated, @Roles or @Permission, or remove the parameter.");
    }

    @Test
    void aMethodsRuleReplacesTheControllers() {
        Compilation compilation = api("@Roles(\"ADMIN\")", """
            @Post("/sign-in") @Public public String signIn() { return ""; }
            @Get public String list() { return ""; }
            @Get("/me") @Authenticated public String me(@CurrentUser Principal user) { return user.subject(); }
            @Delete("/{id}") @Roles(value = {"ADMIN", "OWNER"}, match = ALL) @Permission({"orders:delete", "orders:admin"})
            public void delete(@Param String id) {}
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("// POST /api/sign-in -> Api.signIn (public)\n        app.route(HttpMethod.POST, \"/api/sign-in\", List.of(), "), wiring);
        assertTrue(wiring.contains("// GET /api -> Api.list (role ADMIN)"), wiring);
        assertTrue(wiring.contains("app.access(dev.blackmarlin.core.access.AccessRule.authenticated().anyRole(\"ADMIN\"))"), wiring);
        assertTrue(wiring.contains("// GET /api/me -> Api.me (signed in)"), wiring);
        assertTrue(wiring.contains("AccessRule.authenticated().allRoles(\"ADMIN\", \"OWNER\")"
            + ".anyPermission(\"orders:delete\", \"orders:admin\")"), wiring);
        assertFalse(wiring.contains("sign-in\", List.of(app.access"), wiring);

        String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"access\":{\"public\":true,\"roles\":[],\"rolesMatch\":\"ANY\",\"permissions\":[],"
            + "\"permissionsMatch\":\"ANY\",\"rules\":[],\"roleGroups\":[],\"roleGroupsMatch\":\"ANY\",\"permissionGroups\":[],"
            + "\"permissionGroupsMatch\":\"ANY\",\"summary\":\"public\"}"), metadata);
        assertTrue(metadata.contains("\"summary\":\"roles ADMIN and OWNER, and permissions orders:delete or orders:admin\""), metadata);
    }

    @Test
    void theAccessCheckRunsBeforeTheRoutesGuards() {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("shop.AppModule", IMPORTS + "@Module(controllers = Api.class, providers = Gate.class) public final class AppModule {}");
        sources.put("shop.Gate", IMPORTS + "public class Gate implements dev.blackmarlin.core.http.Guard {"
            + " public boolean canActivate(dev.blackmarlin.core.http.Context ctx) { return true; } }");
        sources.put("shop.Api", IMPORTS + "@Controller(\"/api\") @Authenticated @UseGuards(Gate.class)\npublic class Api {\n"
            + "    @Get public String list() { return \"\"; }\n}");
        Compilation compilation = Compilation.compile(sources);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("List.of(app.access(dev.blackmarlin.core.access.AccessRule.authenticated()), gate.asMiddleware())"),
            wiring);
    }

    @Test
    void aSecondFactorAddsToTheRouteRule() {
        Compilation compilation = api("@Authenticated @SecondFactor", """
            @Get public String list() { return ""; }
            @Post("/payout") @Permission("payouts:edit") @SecondFactor(within = "PT10M") public void payout() {}
            """);
        compilation.assertSucceeded();
        String wiring = compilation.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("// GET /api -> Api.list (signed in, and a second factor)"), wiring);
        assertTrue(wiring.contains("AccessRule.authenticated().withSecondFactor())"), wiring);
        assertTrue(wiring.contains("// POST /api/payout -> Api.payout (permission payouts:edit, and a second factor in the last"
            + " 10 minutes)"), wiring);
        assertTrue(wiring.contains("AccessRule.authenticated().anyPermission(\"payouts:edit\")"
            + ".withSecondFactor(java.time.Duration.parse(\"PT10M\")))"), wiring);
        String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"secondFactor\":\"any\""), metadata);
        assertTrue(metadata.contains("\"secondFactor\":\"PT10M\""), metadata);
    }

    @Test
    void aSecondFactorNeedsASignedInRouteAndADuration() {
        api("", "@Get @Public @SecondFactor public String list() { return \"\"; }")
            .assertError("GET /api (Api.list) is @Public, so nobody signs in and there's no second factor to ask for",
                "Replace @Public with @Authenticated");
        api("@Authenticated", "@Get @SecondFactor(within = \"10m\") public String list() { return \"\"; }")
            .assertError("@SecondFactor(within = \"10m\") on Api.list isn't a positive ISO-8601 duration", "such as \"PT10M\"");
        api("@Authenticated", "@Get @SecondFactor(within = \"PT0S\") public String list() { return \"\"; }")
            .assertError("@SecondFactor(within = \"PT0S\") on Api.list isn't a positive ISO-8601 duration");
    }
}
