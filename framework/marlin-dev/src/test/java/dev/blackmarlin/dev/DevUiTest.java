package dev.blackmarlin.dev;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.dev.app.DevTestModule;
import dev.blackmarlin.dev.app.Prices;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The Dev UI's overview, health, modules, logs and caches. */
@SuppressWarnings("unchecked")
class DevUiTest {

    private static List<Map<String, Object>> list(Object json) {
        return (List<Map<String, Object>>) json;
    }

    private static Map<String, Object> map(Object json) {
        return (Map<String, Object>) json;
    }

    @Test
    void theOverviewTotalsRequestsByRouteSinceStart() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            TestClient client = app.client();
            for (int i = 1; i <= 13; i++) {
                client.get("/orders/" + i);
            }
            client.get("/nowhere");
            Map<String, Object> overview = map(client.get("/_marlin/api/overview").json());

            Map<String, Object> requests = map(overview.get("requests"));
            assertEquals(14, ((Number) requests.get("count")).intValue(), "the Dev UI's own requests aren't counted");
            assertEquals(1, ((Number) requests.get("errors")).intValue());
            List<Map<String, Object>> routes = list(overview.get("routes"));
            assertEquals("/orders/{id}", routes.getFirst().get("route"), "busiest first");
            assertEquals(13, ((Number) routes.getFirst().get("count")).intValue());
            assertTrue(routes.stream().anyMatch(r -> "unmatched".equals(r.get("route"))), routes.toString());
            assertNotNull(routes.getFirst().get("p95Ms"));

            Map<String, Object> pool = list(overview.get("pools")).getFirst();
            assertTrue(pool.get("pool").toString().startsWith("dev-"), pool.toString());
            assertTrue(((Number) pool.get("waits")).intValue() >= 13, pool.toString());
            Map<String, Object> jvm = map(overview.get("jvm"));
            assertTrue(((Number) jvm.get("heapUsed")).longValue() > 0);
            assertTrue(((Number) jvm.get("threads")).intValue() > 0);
        }
    }

    @Test
    void healthAndModulesAreListed() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            Map<String, Object> health = map(app.client().get("/_marlin/api/health").json());
            assertEquals("UP", health.get("status"));
            assertTrue(map(health.get("checks")).keySet().stream().anyMatch(k -> k.contains("db") || k.contains("Db")), health.toString());

            Map<String, Object> module = list(app.client().get("/_marlin/api/modules").json()).stream()
                .filter(m -> m.get("name").equals("DevTestModule")).findFirst().orElseThrow();
            assertEquals(List.of("dev.blackmarlin.dev.app.OrdersController"), module.get("controllers"));
            assertTrue(((List<String>) module.get("providers")).contains("dev.blackmarlin.dev.app.Prices"), module.toString());
        }
    }

    @Test
    void routesShowWhatTheirExceptionsAnswer() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            Map<String, Object> route = list(app.client().get("/_marlin/api/routes").json()).stream()
                .filter(r -> "/orders/{id}".equals(r.get("path"))).findFirst().orElseThrow();
            Map<String, Object> error = list(route.get("errors")).getFirst();
            assertEquals("dev.blackmarlin.dev.app.OrderNotFound", error.get("exception"));
            assertEquals(404, ((Number) error.get("status")).intValue());
            assertEquals("Order not found", error.get("title"));
            assertEquals("public", route.get("access"), "who may call it, as the build resolved it");
        }
    }

    @Test
    void logsAreKeptNewestFirstAndFilteredByLevelAndRequest() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            TestClient client = app.client();
            client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/logs/clear", "");
            client.withHeader("X-Request-Id", "order-4-request").get("/orders/4");
            client.get("/orders/13");

            List<Map<String, Object>> all = list(map(client.get("/_marlin/api/logs").json()).get("events"));
            Map<String, Object> newest = all.getFirst();
            assertEquals("dev.blackmarlin.http", newest.get("logger"), "the framework's own line about the 500 comes last");
            Map<String, Object> error = all.get(1);
            assertEquals("ERROR", error.get("level"));
            assertEquals("Couldn't load the order", error.get("message"));
            assertEquals(Map.of("order", "13"), error.get("values"));
            assertEquals(newest.get("requestId"), error.get("requestId"));
            assertTrue(error.get("error").toString().contains("Order 13 has no customer"));
            assertTrue(all.stream().noneMatch(e -> "DEBUG".equals(e.get("level"))), "only what the log level lets through is kept");

            List<Map<String, Object>> warnings = list(map(client.get("/_marlin/api/logs?level=warn").json()).get("events"));
            assertTrue(warnings.stream().allMatch(e -> List.of("WARN", "ERROR").contains(e.get("level"))), warnings.toString());
            assertTrue(warnings.stream().anyMatch(e -> "WARN".equals(e.get("level"))));

            List<Map<String, Object>> one = list(map(client.get("/_marlin/api/logs?request=order-4-request").json()).get("events"));
            assertEquals(1, one.size(), one.toString());
            assertEquals("Order is waiting for payment", one.getFirst().get("message"));

            assertEquals(400, client.get("/_marlin/api/logs?level=loud").status());
            assertEquals(403, client.post("/_marlin/api/logs/clear", "").status(), "actions need the Dev UI header");
        }
    }

    @Test
    void queriesCarryTheRequestIdTheLogsUse() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            app.client().withHeader("X-Request-Id", "abc-123").get("/orders/1");
            Map<String, Object> recent = list(map(app.client().get("/_marlin/api/queries").json()).get("requests")).getFirst();
            assertEquals("abc-123", recent.get("requestId"));
        }
    }

    @Test
    void cachesAreListedAndCleared() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            TestClient client = app.client();
            client.get("/orders/1");
            client.get("/orders/6");
            Map<String, Object> prices = list(client.get("/_marlin/api/caches").json()).getFirst();
            assertEquals("prices", prices.get("name"));
            assertEquals(600, ((Number) prices.get("ttlSeconds")).intValue());
            assertEquals(1, ((Number) prices.get("hits")).intValue());

            assertEquals(403, client.post("/_marlin/api/caches/clear?name=prices", "").status());
            assertEquals(404, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/caches/clear?name=nope", "").status());
            assertEquals(204, client.withHeader("X-Marlin-Dev", "1").post("/_marlin/api/caches/clear?name=prices", "").status());
            client.get("/orders/11");
            assertEquals(2, app.get(Prices.class).loads.get(), "cleared, so price 1 loaded again");
        }
    }

    @Test
    void outsideDevModeNoneOfItIsThere() {
        try (TestApp app = TestApp.builder(DevTestModule.class).property("marlin.dev.enabled", "false").start()) {
            for (String path : List.of("/_marlin", "/_marlin/api/overview", "/_marlin/api/logs", "/_marlin/api/caches", "/_marlin/api/modules")) {
                assertEquals(404, app.client().get(path).status(), path);
            }
        }
    }

    @Test
    void thePageHasEverySection() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            String page = app.client().get("/_marlin").body();
            for (String id : List.of("overview", "queries", "logs", "caches", "health", "modules", "routes-section", "locks-section",
                "devices-section", "network-section", "webhooks-section", "flags-section", "sql-section")) {
                assertTrue(page.contains("id=\"" + id + "\""), id);
            }
            assertTrue(page.trim().endsWith("</html>"));
        }
    }

    @Test
    void thePageAsksOnlyForTheSectionsTheAppServes() {
        try (TestApp app = TestApp.start(DevTestModule.class)) {
            String page = app.client().get("/_marlin").body();
            int start = page.indexOf("const MARLIN_ROUTES = new Set([");
            assertTrue(start >= 0, "the page lists the app's Dev UI routes");
            String routes = page.substring(start, page.indexOf("]);", start));
            assertTrue(routes.contains("\"GET /_marlin/api/overview\"") && routes.contains("\"GET /_marlin/api/caches\""), routes);
            // marlin-scheduler and marlin-mail aren't on this app's classpath, so the page skips their sections.
            assertTrue(!routes.contains("/_marlin/api/jobs") && !routes.contains("/_marlin/api/mail"), routes);
            assertTrue(!page.contains("/*marlin:routes*/"));
        }
    }
}
