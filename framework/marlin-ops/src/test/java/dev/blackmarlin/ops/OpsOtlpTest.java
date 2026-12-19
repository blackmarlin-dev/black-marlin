package dev.blackmarlin.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.ops.app.OpsTestModule;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Pushing metrics as OTLP/HTTP JSON. */
@SuppressWarnings("unchecked")
class OpsOtlpTest {

    private static final String API_KEY = "test-only-otlp-key-0123456789";

    @Test
    void pushesCountersGaugesAndTimersWithTheResourceAndHeaders() throws Exception {
        try (StubServer collector = StubServer.start();
             TestApp app = TestApp.builder(OpsTestModule.class)
                 .property("app.name", "orders")
                 .property("app.version", "1.4.2")
                 .property("marlin.ops.otlp.endpoint", collector.url())
                 .property("marlin.ops.otlp.headers.x-api-key", API_KEY)
                 .start()) {
            collector.on("POST", "/v1/metrics").reply(200, Map.of());
            app.client().get("/hello/ada");
            app.client().get("/hello/grace");

            assertEquals(200, app.get(OpsOtlp.class).push());

            StubServer.Request push = collector.lastRequest();
            assertEquals("/v1/metrics", push.path());
            assertEquals("application/json", push.header("Content-Type").orElseThrow());
            assertEquals(API_KEY, push.header("x-api-key").orElseThrow());
            Map<String, Object> body = push.json(Map.class);
            Map<String, Object> resourceMetrics = ((List<Map<String, Object>>) body.get("resourceMetrics")).getFirst();
            Map<String, String> resource = values((List<Map<String, Object>>) ((Map<String, Object>) resourceMetrics.get("resource")).get("attributes"));
            assertEquals("orders", resource.get("service.name"));
            assertEquals("1.4.2", resource.get("service.version"));
            assertTrue(resource.containsKey("service.instance.id"), resource.toString());
            assertTrue(resource.containsKey("host.name"), resource.toString());
            assertEquals("black-marlin", resource.get("telemetry.sdk.name"));

            Map<String, Object> scope = ((List<Map<String, Object>>) resourceMetrics.get("scopeMetrics")).getFirst();
            List<Map<String, Object>> metrics = (List<Map<String, Object>>) scope.get("metrics");

            Map<String, Object> requests = metric(metrics, "http.server.requests");
            assertEquals("s", requests.get("unit"));
            Map<String, Object> histogram = (Map<String, Object>) requests.get("histogram");
            assertEquals(2L, ((Number) histogram.get("aggregationTemporality")).longValue(), "cumulative");
            Map<String, Object> hello = ((List<Map<String, Object>>) histogram.get("dataPoints")).stream()
                .filter(p -> "/hello/{name}".equals(values((List<Map<String, Object>>) p.get("attributes")).get("route")))
                .findFirst().orElseThrow();
            assertEquals("2", hello.get("count"));
            assertEquals(16, ((List<?>) hello.get("bucketCounts")).size());
            assertEquals(15, ((List<?>) hello.get("explicitBounds")).size());
            assertEquals(2L, ((List<String>) hello.get("bucketCounts")).stream().mapToLong(Long::parseLong).sum());
            assertTrue(Long.parseLong((String) hello.get("startTimeUnixNano")) < Long.parseLong((String) hello.get("timeUnixNano")));

            Map<String, Object> heap = metric(metrics, "jvm.memory.used");
            assertEquals("By", heap.get("unit"));
            assertTrue(heap.containsKey("gauge"), heap.toString());

            Map<String, Object> gc = metric(metrics, "jvm.gc.collections");
            Map<String, Object> sum = (Map<String, Object>) gc.get("sum");
            assertEquals(true, sum.get("isMonotonic"));
            assertEquals(2L, ((Number) sum.get("aggregationTemporality")).longValue());

            assertFalse(app.app().config().describe().getOrDefault("marlin.ops.otlp.headers.x-api-key", "").contains(API_KEY),
                "the API key is masked wherever config is shown");
        }
    }

    @Test
    void pushesOnceMoreWhenTheAppStops() {
        try (StubServer collector = StubServer.start()) {
            collector.on("POST", "/v1/metrics").reply(200, Map.of());
            TestApp app = TestApp.builder(OpsTestModule.class).property("marlin.ops.otlp.endpoint", collector.url() + "/").start();
            assertEquals(0, collector.requests().size(), "the first push waits an interval");
            app.close();
            assertEquals(1, collector.requests().size());
        }
    }

    @Test
    void aFailingCollectorDoesntStopTheApp() throws Exception {
        try (StubServer collector = StubServer.start();
             TestApp app = TestApp.builder(OpsTestModule.class)
                 .property("marlin.ops.otlp.endpoint", collector.url())
                 .property("marlin.ops.otlp.interval", "PT1S")
                 .start()) {
            collector.on("POST", "/v1/metrics").reply(503, Map.of("error", "busy"));
            assertEquals(503, app.get(OpsOtlp.class).push());
            assertEquals(200, app.client().get("/hello/ada").status());
        }
    }

    @Test
    void offWithoutAnEndpoint() {
        try (TestApp app = TestApp.start(OpsTestModule.class)) {
            assertEquals(Optional.empty(), app.app().container().find(OpsOtlp.class));
        }
    }

    @Test
    void theEndpointGetsTheMetricsPathUnlessItHasIt() {
        assertEquals("http://collector:4318/v1/metrics", OpsOtlp.endpoint("http://collector:4318").toString());
        assertEquals("https://otlp.example.com/otlp/v1/metrics", OpsOtlp.endpoint("https://otlp.example.com/otlp/").toString());
        assertEquals("http://collector:4318/v1/metrics", OpsOtlp.endpoint("http://collector:4318/v1/metrics").toString());
        ConfigException grpc = assertThrows(ConfigException.class, () -> OpsOtlp.endpoint("collector:4317"));
        assertTrue(grpc.getMessage().contains("http://otel-collector:4318"), grpc.getMessage());
    }

    private static Map<String, Object> metric(List<Map<String, Object>> metrics, String name) {
        return metrics.stream().filter(m -> name.equals(m.get("name"))).findFirst()
            .orElseThrow(() -> new AssertionError("no " + name + " in " + metrics.stream().map(m -> m.get("name")).toList()));
    }

    private static Map<String, String> values(List<Map<String, Object>> attributes) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Map<String, Object> a : attributes) {
            out.put((String) a.get("key"), (String) ((Map<String, Object>) a.get("value")).get("stringValue"));
        }
        return out;
    }
}
