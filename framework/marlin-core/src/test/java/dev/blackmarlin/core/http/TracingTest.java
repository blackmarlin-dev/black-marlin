package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.tracing.TraceContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** W3C trace context on requests: continued, started, and shown where a user's report leads (ADR 0076). */
class TracingTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT = "00f067aa0ba902b7";
    private static final String TRACEPARENT = "00-" + TRACE + "-" + PARENT + "-01";

    @Test
    void aValidTraceparentIsContinuedWithANewSpan() {
        TraceContext trace = TraceContext.continued(TRACEPARENT, "rojo=00f067aa0ba902b7,congo=t61rcWkgMzE").orElseThrow();
        assertEquals(TRACE, trace.traceId());
        assertEquals(PARENT, trace.parentId());
        assertEquals("01", trace.flags(), "the caller's sampling decision is kept");
        assertEquals("rojo=00f067aa0ba902b7,congo=t61rcWkgMzE", trace.traceState(), "tracestate passes through");
        assertTrue(trace.spanId().matches("[0-9a-f]{16}") && !trace.spanId().equals(PARENT), trace.spanId());
        assertEquals("00-" + TRACE + "-" + trace.spanId() + "-01", trace.traceparent());
        assertTrue(TraceContext.continued("01-" + TRACE + "-" + PARENT + "-01-what-comes-later", null).isPresent(),
            "a later version may add fields");
    }

    @Test
    void anInvalidTraceparentIsIgnored() {
        for (String bad : List.of("", "garbage", "00-" + TRACE + "-" + PARENT, "00-" + TRACE.toUpperCase() + "-" + PARENT + "-01",
            "00-00000000000000000000000000000000-" + PARENT + "-01", "00-" + TRACE + "-0000000000000000-01",
            "ff-" + TRACE + "-" + PARENT + "-01", "00-" + TRACE + "-" + PARENT + "-01-extra", "00_" + TRACE + "_" + PARENT + "_01",
            "0g-" + TRACE + "-" + PARENT + "-01")) {
            assertEquals(Optional.empty(), TraceContext.continued(bad, null), bad);
        }
        TraceContext started = TraceContext.continuedOrStarted("garbage", "rojo=1");
        assertTrue(started.traceId().matches("[0-9a-f]{32}"), started.traceId());
        assertNull(started.parentId());
        assertNull(started.traceState(), "a tracestate without its traceparent means nothing");
        assertEquals("00", started.flags());
        assertNull(TraceContext.continued(TRACEPARENT, "x".repeat(513)).orElseThrow().traceState(), "too long to pass on");
    }

    private static HttpPipeline pipeline(String... args) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/trace", List.of(), ctx -> ctx.text(ctx.traceId() + " " + ctx.spanId()
            + " " + TraceContext.current().map(TraceContext::traceId).orElse("none")), "test", false));
        router.add(new Route(HttpMethod.GET, "/missing", List.of(), ctx -> {
            throw HttpStatusException.notFound("Order 7 not found");
        }, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), args, Map.of(), TracingTest.class.getClassLoader());
        return new HttpPipeline(router, List.of(), null, config, false);
    }

    private static FakeExchange get(HttpPipeline pipeline, String path, Map<String, String> headers) {
        FakeExchange exchange = new FakeExchange("GET", path, headers, "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static String body(FakeExchange exchange) {
        return new String(exchange.responseBody, StandardCharsets.UTF_8);
    }

    @Test
    void aRequestContinuesTheCallersTraceOrStartsOne() {
        HttpPipeline pipeline = pipeline();
        String[] continued = body(get(pipeline, "/trace", Map.of("traceparent", TRACEPARENT))).split(" ");
        assertEquals(TRACE, continued[0]);
        assertNotEquals(PARENT, continued[1], "this hop has its own span");
        assertEquals(TRACE, continued[2], "TraceContext.current() is the request's");

        String[] started = body(get(pipeline, "/trace", Map.of())).split(" ");
        assertTrue(started[0].matches("[0-9a-f]{32}"), started[0]);
        assertNotEquals(started[0], body(get(pipeline, "/trace", Map.of())).split(" ")[0], "each request starts its own");
        assertNull(get(pipeline, "/trace", Map.of()).headers.get("traceresponse"), "off by default");
    }

    @Test
    void problemsCarryTheTraceIdSoAReportLeadsToTheLogs() {
        FakeExchange missing = get(pipeline(), "/missing", Map.of("traceparent", TRACEPARENT));
        assertEquals(404, missing.status);
        Map<?, ?> problem = Json.read(body(missing), Map.class);
        assertEquals(TRACE, problem.get("traceId"));
        assertEquals("Order 7 not found", problem.get("detail"));
    }

    @Test
    void traceresponseIsSentWhenAskedFor() {
        FakeExchange answered = get(pipeline("--marlin.tracing.response-header=true"), "/trace",
            Map.of("traceparent", TRACEPARENT));
        String span = body(answered).split(" ")[1];
        assertEquals("00-" + TRACE + "-" + span + "-01", answered.headers.get("traceresponse"));
    }

    @Test
    void tracingCanBeTurnedOff() {
        HttpPipeline off = pipeline("--marlin.tracing.enabled=false");
        assertEquals("null null none", body(get(off, "/trace", Map.of("traceparent", TRACEPARENT))));
        Map<?, ?> problem = Json.read(body(get(off, "/missing", Map.of())), Map.class);
        assertFalse(problem.containsKey("traceId"));
    }
}
