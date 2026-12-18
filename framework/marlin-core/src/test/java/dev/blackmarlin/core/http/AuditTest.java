package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.blackmarlin.core.access.AccessCheck;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.core.audit.AuditSink;
import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class AuditTest {

    private final List<AuditEvent> events = new CopyOnWriteArrayList<>();
    private final Audit audit = new Audit(List.of(events::add), false, Clock.systemUTC());

    private HttpPipeline pipeline(Route... routes) {
        Router router = new Router();
        for (Route route : routes) {
            router.add(route);
        }
        Config config = Config.load(Path.of("build/no-config-here"),
            new String[] {"--marlin.server.trusted-proxies=127.0.0.1"}, Map.of(), getClass().getClassLoader());
        return new HttpPipeline(router, List.of(), List.of(), null, config, false).audit(audit);
    }

    /** Stands in for an authenticator: the caller comes from a test header. */
    private static final Middleware CALLER = (ctx, next) -> {
        ctx.header("X-Caller").ifPresent(id -> ctx.attribute(Context.SUBJECT, id));
        next.run();
    };

    private static FakeExchange send(HttpPipeline pipeline, String method, String path, Map<String, String> headers) {
        FakeExchange exchange = new FakeExchange(method, path, headers, "{}");
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void eventsInARequestCarryTheCallerRequestAndAddress() {
        HttpPipeline pipeline = pipeline(new Route(HttpMethod.POST, "/orders/{id}/refund", List.of(CALLER), List.of(), ctx -> {
            Audit.success("order.refunded", ctx.pathParam("id"), Map.of("amount", 1250));
            ctx.noContent();
        }, "t", false));
        FakeExchange response = send(pipeline, "POST", "/orders/o-7/refund",
            Map.of("X-Caller", "ada", "X-Forwarded-For", "203.0.113.7", "X-Request-Id", "req-1"));

        assertEquals(204, response.status);
        AuditEvent event = events.getFirst();
        assertEquals("order.refunded", event.action());
        assertEquals(AuditEvent.Outcome.SUCCESS, event.outcome());
        assertEquals("ada", event.actor());
        assertEquals("o-7", event.target());
        assertEquals("POST /orders/o-7/refund", event.request());
        assertEquals("req-1", event.requestId());
        assertEquals("203.0.113.7", event.ip());
        assertEquals(Map.of("amount", "1250"), event.details());
        assertEquals("order.refunded success actor=ada target=o-7 request=POST /orders/o-7/refund ip=203.0.113.7 amount=1250",
            event.toString());
    }

    @Test
    void aDeniedRouteIsRecorded() {
        HttpPipeline pipeline = pipeline(new Route(HttpMethod.DELETE, "/users/{id}", List.of(CALLER), List.of(), ctx -> {
            throw AccessCheck.denied("role ADMIN");
        }, "t", false));
        assertEquals(403, send(pipeline, "DELETE", "/users/u1", Map.of("X-Caller", "bob")).status);
        AuditEvent event = events.getFirst();
        assertEquals("access.denied", event.action());
        assertEquals(AuditEvent.Outcome.DENIED, event.outcome());
        assertEquals("bob", event.actor());
        assertEquals(Map.of("needs", "role ADMIN"), event.details());
    }

    @Test
    void onlyTheFirstRefusalOfABurstIsRecorded() {
        RateLimitStore store = new InMemoryRateLimitStore();
        HttpPipeline pipeline = pipeline(new Route(HttpMethod.POST, "/sign-in", List.of(), List.of(
            new RateLimitInterceptor(() -> store, 2, Duration.ofHours(1), RateLimitInterceptor.By.IP)),
            ctx -> ctx.text("ok"), "t", false));
        for (int i = 0; i < 6; i++) {
            send(pipeline, "POST", "/sign-in", Map.of());
        }
        assertEquals(1, events.size(), events.toString());
        assertEquals("rate-limit.exceeded", events.getFirst().action());
        assertEquals(Map.of("limit", "2 per hour", "by", "ip"), events.getFirst().details());
    }

    @Test
    void aFailingSinkDoesntFailTheRequestOrStopOtherSinks() {
        AuditSink broken = event -> {
            throw new IllegalStateException("SIEM is down");
        };
        Audit both = new Audit(List.of(broken, events::add), false, Clock.systemUTC());
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/x", List.of(), List.of(), ctx -> {
            Audit.failure("thing.done", null, Map.of());
            ctx.text("still ok");
        }, "t", false));
        Config config = Config.load(Path.of("build/no-config-here"), new String[0], Map.of(), getClass().getClassLoader());
        FakeExchange response = send(new HttpPipeline(router, List.of(), null, config, false).audit(both), "GET", "/x", Map.of());
        assertEquals(200, response.status);
        assertEquals(1, events.size());
    }

    @Test
    void outsideARequestEventsGoToTheLatestInstalledAudit() {
        Audit before = Audit.current();
        try {
            audit.install();
            assertSame(audit, Audit.current());
            Map<String, Object> details = new java.util.HashMap<>();
            details.put("skipped", null);
            Audit.success("job.ran", "nightly", details);
            AuditEvent event = events.getFirst();
            assertNull(event.actor());
            assertNull(event.request());
            assertNull(event.ip());
            assertEquals(Map.of(), event.details(), "null details are left out");
        } finally {
            before.install();
        }
    }
}
