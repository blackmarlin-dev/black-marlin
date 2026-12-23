package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code @Global} modules (ADR 0057): exports injectable everywhere, within the limits the build checks. */
class GlobalModulesTest {

    private static final String HEADER = "import dev.blackmarlin.annotations.*;\nimport dev.blackmarlin.annotations.Module;\n";
    private static final String COMMON = "@Global @Module(providers = {Stamp.class, Secret.class}, exports = Stamp.class)";
    private static final String ORDERS = "@Module(controllers = OrdersController.class)";
    private static final String ROOT = "@Module(imports = {OrdersModule.class, CommonModule.class})";

    /** Orders uses common's Stamp without importing it; the root lists orders before common. */
    private static Map<String, String> app(String common, String orders, String root, String ordersNeeds) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("app.AppModule", "package app;\n" + HEADER + "import app.common.CommonModule;\nimport app.orders.OrdersModule;\n"
            + root + "\npublic final class AppModule {}");
        sources.put("app.common.Stamp", "package app.common;\npublic class Stamp { public String now() { return \"t\"; } }");
        sources.put("app.common.Secret", "package app.common;\npublic class Secret {}");
        sources.put("app.common.CommonModule", "package app.common;\n" + HEADER + "import app.orders.OrdersModule;\n"
            + common + "\npublic final class CommonModule {}");
        sources.put("app.orders.OrdersController", "package app.orders;\n" + HEADER
            + "@Controller(\"/orders\") @Public public class OrdersController {\n"
            + "    private final String now;\n"
            + "    public OrdersController(" + ordersNeeds + " needed) { this.now = String.valueOf(needed instanceof app.common.Stamp s ? s.now() : \"?\"); }\n"
            + "    @Get public String list() { return now; }\n}");
        sources.put("app.orders.OrdersModule", "package app.orders;\n" + HEADER + "import app.common.CommonModule;\n"
            + orders + "\npublic final class OrdersModule {}");
        return sources;
    }

    private static Compilation compile(String common, String orders, String root, String needs) {
        return Compilation.compile(app(common, orders, root, needs));
    }

    @Test
    void everyModuleInjectsAGlobalModulesExportsAndItStartsFirst() throws Exception {
        Compilation c = compile(COMMON, ORDERS, ROOT, "app.common.Stamp");
        c.assertSucceeded();
        String wiring = c.generatedSource("app.orders.OrdersModule_Wiring");
        assertTrue(wiring.contains("public List<ModuleWiring> globals() {\n        return List.of(new app.common.CommonModule_Wiring());"),
            wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"type\":\"app.common.CommonModule\"") && metadata.contains("\"global\":true"), metadata);
        assertEquals(1, metadata.split("\"global\":true", -1).length - 1, "only CommonModule is global: " + metadata);

        // The root lists OrdersModule first, and a slice test starts OrdersModule alone: both find Stamp.
        for (String root : new String[] {"app.AppModule", "app.orders.OrdersModule"}) {
            RunningApp running = Marlin.create(c.load(root), "--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
                "--marlin.server.engine=jdk").listen();
            try {
                HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(running.url() + "/orders")).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode(), root + ": " + response.body());
                assertEquals("\"t\"", response.body(), root);
            } finally {
                running.stop();
            }
        }
    }

    @Test
    void providersAGlobalModuleDoesntExportStayPrivate() {
        Compilation c = compile(COMMON, ORDERS, ROOT, "app.common.Secret");
        c.assertError("OrdersController needs Secret, but OrdersModule doesn't provide it and none of its imports export it.");
    }

    @Test
    void onlyTheRootModuleImportsAGlobalModule() {
        Compilation c = compile(COMMON, "@Module(imports = CommonModule.class, controllers = OrdersController.class)", ROOT,
            "app.common.Stamp");
        c.assertError("OrdersModule imports CommonModule, which is @Global: its exports can be injected in every module once the"
            + " root module imports it. Remove CommonModule from OrdersModule's imports, and import it in AppModule.");
    }

    @Test
    void aGlobalModuleNoModuleImportsExportsNothing() {
        Compilation c = compile(COMMON, ORDERS, "@Module(imports = OrdersModule.class)", "app.common.Stamp");
        c.assertError("OrdersController needs Stamp, which CommonModule exports. CommonModule is @Global, but no module imports it:"
            + " import it once, in the root module.");
    }

    @Test
    void aModuleTheGlobalImportsCantUseItsExports() {
        Compilation c = compile("@Global @Module(imports = OrdersModule.class, providers = {Stamp.class, Secret.class}, exports = Stamp.class)",
            ORDERS, ROOT, "app.common.Stamp");
        c.assertError("OrdersController needs Stamp, which CommonModule exports as a @Global module, but CommonModule imports"
            + " OrdersModule, directly or through other modules, so OrdersModule starts first.");
    }

    @Test
    void globalNeedsModule() {
        Map<String, String> sources = app(COMMON, ORDERS, ROOT, "app.common.Stamp");
        sources.put("app.common.Helper", "package app.common;\n" + HEADER + "@Global public class Helper {}");
        Compilation c = Compilation.compile(sources);
        c.assertError("@Global goes on a @Module class: it makes the module's exports injectable in every module. Add @Module(...)"
            + " to Helper, or remove @Global.");
    }

    @Test
    void aGlobalModuleMayImportAnother() {
        Map<String, String> sources = app(COMMON, ORDERS,
            "@Module(imports = {OrdersModule.class, CommonModule.class, app.audit.AuditModule.class})", "app.common.Stamp");
        sources.put("app.audit.Audit", "package app.audit;\npublic class Audit { public Audit(app.common.Stamp stamp) {} }");
        sources.put("app.audit.AuditModule", "package app.audit;\n" + HEADER
            + "@Global @Module(imports = app.common.CommonModule.class, providers = Audit.class, exports = Audit.class)\n"
            + "public final class AuditModule {}");
        Compilation c = Compilation.compile(sources);
        c.assertSucceeded();
        assertFalse(c.generatedSource("app.audit.AuditModule_Wiring").contains("globals()"),
            "AuditModule imports CommonModule, so it needs no globals(): " + c.generatedSource("app.audit.AuditModule_Wiring"));
    }
}
