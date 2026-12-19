package dev.blackmarlin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.ops.app.OpsTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The ops view's page and the snapshot it reads. */
class OpsViewTest {

    private static final String TOKEN = "test-only-ops-token-0123456789abcdef";

    @Test
    void thePageHoldsNoDataAndLoadsNothingFromElsewhere() {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            TestResponse page = app.client().anonymous().get("/_marlin/ops");
            assertEquals(200, page.status());
            assertTrue(page.body().contains("<title>Ops · Black Marlin</title>"));
            assertEquals(OpsPage.CONTENT_SECURITY_POLICY, page.header("Content-Security-Policy").orElseThrow());
            assertEquals("no-store", page.header("Cache-Control").orElseThrow());
            assertTrue(!page.body().contains("src=\"http") && !page.body().contains("href=\"http"), "no third-party scripts or styles");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSnapshotHasHistoryRoutesAndHealth() {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            OpsSampler sampler = app.get(OpsSampler.class);
            TestClient client = app.client();
            sampler.sample();
            for (int i = 1; i <= 26; i++) {
                client.get("/reports/" + i);
            }
            client.get("/hello/ada");
            sampler.sample();

            TestClient ops = app.client().anonymous().withHeader("Authorization", "Bearer " + TOKEN);
            assertEquals(401, app.client().anonymous().get("/_marlin/ops/api/snapshot").status());
            Map<String, Object> snapshot = (Map<String, Object>) ops.get("/_marlin/ops/api/snapshot?history=true").json();

            Map<String, Object> instance = (Map<String, Object>) snapshot.get("instance");
            assertEquals(Marlin.VERSION, instance.get("marlin"));
            assertEquals(List.of("test"), instance.get("profiles"));

            // The app's own sampler may have ticked too, so the requests can span several points.
            List<Map<String, Object>> history = (List<Map<String, Object>>) snapshot.get("history");
            assertTrue(!history.isEmpty());
            Map<String, Object> latest = (Map<String, Object>) snapshot.get("latest");
            assertEquals(history.getLast(), latest);
            assertTrue(history.stream().anyMatch(p -> ((Number) p.get("rps")).doubleValue() > 0), history.toString());
            assertTrue(history.stream().anyMatch(p -> ((Number) p.get("errorRate")).doubleValue() > 0), "2 of 27 failed: " + history);
            assertTrue(((Number) latest.get("heapUsed")).doubleValue() > 0);

            List<Map<String, Object>> routes = (List<Map<String, Object>>) snapshot.get("routes");
            Map<String, Object> reports = routes.stream().filter(r -> r.get("name").equals("GET /reports/{id}")).findFirst().orElseThrow();
            assertEquals(26, ((Number) reports.get("count")).intValue());
            assertEquals(2, ((Number) reports.get("errors")).intValue());
            assertTrue(((Number) reports.get("p95")).doubleValue() >= ((Number) reports.get("p50")).doubleValue());
            assertEquals("GET /reports/{id}", routes.getFirst().get("name"), "sorted by total time: the slow route first");
            assertTrue(routes.stream().noneMatch(r -> ((String) r.get("name")).contains("/_marlin")));

            Map<String, Object> health = (Map<String, Object>) snapshot.get("health");
            assertEquals("UP", health.get("status"));
            assertEquals(List.of(), snapshot.get("pools"), "no database in this app");
            assertNotNull(snapshot.get("windowSeconds"));

            Map<String, Object> next = (Map<String, Object>) ops.get("/_marlin/ops/api/snapshot").json();
            assertTrue(!next.containsKey("history"), "later polls only get the latest point");
        }
    }
}
