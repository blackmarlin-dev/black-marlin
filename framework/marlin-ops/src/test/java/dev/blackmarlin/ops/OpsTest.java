package dev.blackmarlin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.ops.app.OpsTestModule;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import org.junit.jupiter.api.Test;

/** The metrics endpoint: who can reach it and what Prometheus reads. */
class OpsTest {

    private static final String TOKEN = "test-only-ops-token-0123456789abcdef";

    @Test
    void prometheusReadsRequestAndJvmMetricsWithTheToken() {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            assertEquals(200, app.client().get("/hello/ada").status());
            app.client().get("/hello/grace");
            app.client().get("/nowhere");

            TestResponse metrics = app.client().anonymous().withHeader("Authorization", "Bearer " + TOKEN).get("/_marlin/ops/metrics");
            assertEquals(200, metrics.status(), metrics.body());
            assertEquals("text/plain; version=0.0.4; charset=utf-8", metrics.header("Content-Type").orElseThrow());
            assertEquals("no-store", metrics.header("Cache-Control").orElseThrow());
            String body = metrics.body();
            assertTrue(body.contains("# TYPE http_server_requests_seconds histogram\n"), body);
            assertTrue(body.contains("http_server_requests_seconds_count{method=\"GET\",route=\"/hello/{name}\",status=\"2xx\"} 2\n"), body);
            assertTrue(body.contains("http_server_requests_seconds_bucket{method=\"GET\",route=\"/hello/{name}\",status=\"2xx\",le=\"+Inf\"} 2\n"), body);
            assertTrue(body.contains("http_server_requests_seconds_count{method=\"GET\",route=\"unmatched\",status=\"4xx\"} 1\n"), body);
            assertTrue(!body.contains("route=\"/_marlin"), "the scrape itself isn't counted");
            assertTrue(body.contains("# TYPE jvm_memory_used_bytes gauge\njvm_memory_used_bytes{area=\"heap\"} "), body);
            assertTrue(body.contains("# TYPE jvm_gc_collections_total counter\n"), body);
            assertTrue(body.contains("http_server_active_requests 1\n"), "the scrape is in flight: " + body);
        }
    }

    @Test
    void withoutTheTokenAUserNeedsThePermission() {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            assertEquals(401, app.client().anonymous().get("/_marlin/ops/metrics").status());
            assertEquals(401, app.client().anonymous().withHeader("Authorization", "Bearer " + TOKEN + "x").get("/_marlin/ops/metrics").status());
            assertEquals(403, app.client().as(TestUser.of("dev").roles("admin")).get("/_marlin/ops/metrics").status());
            assertEquals(200, app.client().as(TestUser.of("sre").permissions("ops:view")).get("/_marlin/ops/metrics").status());
        }
    }

    @Test
    void offUnlessEnabled() {
        try (TestApp app = TestApp.builder(OpsTestModule.class).property("marlin.ops.enabled", "false").start()) {
            assertEquals(404, app.client().anonymous().withHeader("Authorization", "Bearer " + TOKEN).get("/_marlin/ops/metrics").status());
        }
    }

    @Test
    void aShortTokenOrNoWayInStopsStartup() {
        IllegalStateException shortToken = assertThrows(IllegalStateException.class,
            () -> TestApp.builder(OpsTestModule.class).property("marlin.ops.token", "letmein").start().close());
        assertTrue(messages(shortToken).contains("marlin.ops.token is 7 characters; use at least 24, such as one from"
            + " `marlin secrets set marlin.ops.token --generate`."), messages(shortToken));

        IllegalStateException nobody = assertThrows(IllegalStateException.class,
            () -> Marlin.create(OpsTestModule.class, "--marlin.ops.enabled=true", "--marlin.server.port=0").listen().stop());
        assertTrue(messages(nobody).contains("marlin.ops.enabled is true, but nobody can reach the ops routes: set marlin.ops.token"),
            messages(nobody));
    }

    private static String messages(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            all.append(c.getMessage()).append(" | ");
        }
        return all.toString();
    }
}
