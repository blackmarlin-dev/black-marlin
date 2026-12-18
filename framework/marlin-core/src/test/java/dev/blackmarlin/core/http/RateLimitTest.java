package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class RateLimitTest {

    /** A clock the test moves by hand, starting at the beginning of a minute. */
    private final AtomicLong now = new AtomicLong(1_800_000_000_000L - 1_800_000_000_000L % 60_000);
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }
    };
    private final RateLimitStore store = new InMemoryRateLimitStore(clock);
    private final AtomicInteger runs = new AtomicInteger();

    private HttpPipeline pipeline(RateLimitInterceptor.By by, Interceptor... more) {
        Middleware caller = (ctx, next) -> {
            ctx.header("X-Caller").ifPresent(id -> ctx.attribute(Context.SUBJECT, id));
            next.run();
        };
        List<Interceptor> interceptors = new java.util.ArrayList<>(List.of(more));
        interceptors.add(new RateLimitInterceptor(() -> store, 3, Duration.ofMinutes(1), by));
        Router router = new Router();
        router.add(new Route(HttpMethod.POST, "/sign-in", List.of(caller), interceptors,
            ctx -> ctx.json(Map.of("run", runs.incrementAndGet())), "test", false));
        Config config = Config.load(Path.of("build/no-config-here"),
            new String[] {"--marlin.server.trusted-proxies=127.0.0.1"}, Map.of(), getClass().getClassLoader());
        return new HttpPipeline(router, List.of(), List.of(), null, config, false);
    }

    private static FakeExchange post(HttpPipeline pipeline, Map<String, String> headers) {
        FakeExchange exchange = new FakeExchange("POST", "/sign-in", headers, "{}");
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void theLimitIsEnforcedWithHeadersAndRetryAfter() {
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.IP);
        FakeExchange first = post(pipeline, Map.of());
        assertEquals(200, first.status);
        assertEquals("3", first.headers.get("RateLimit-Limit"));
        assertEquals("2", first.headers.get("RateLimit-Remaining"));
        assertEquals("60", first.headers.get("RateLimit-Reset"));
        post(pipeline, Map.of());
        assertEquals("0", post(pipeline, Map.of()).headers.get("RateLimit-Remaining"));

        FakeExchange refused = post(pipeline, Map.of());
        assertEquals(429, refused.status);
        assertEquals(3, runs.get(), "a refused request doesn't run the handler");
        assertEquals("0", refused.headers.get("RateLimit-Remaining"));
        assertEquals("application/problem+json", refused.headers.get("Content-Type"));
        assertTrue(refused.bodyText().contains("allows 3 per minute"), refused.bodyText());
        // The four requests in this window weigh 4 into the next; one more fits once half has slid out.
        assertEquals("90", refused.headers.get("Retry-After"));
    }

    @Test
    void theWindowSlides() {
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.IP);
        for (int i = 0; i < 3; i++) {
            post(pipeline, Map.of());
        }
        now.addAndGet(60_000);              // the start of the next window: the previous one still weighs fully
        assertEquals(429, post(pipeline, Map.of()).status);
        now.addAndGet(50_000);              // 5/6 of it has slid out: 3 × 1/6 + 2 = 2.5 ≤ 3
        assertEquals(200, post(pipeline, Map.of()).status);
        now.addAndGet(120_000);             // two windows later, nothing is left
        FakeExchange fresh = post(pipeline, Map.of());
        assertEquals("2", fresh.headers.get("RateLimit-Remaining"));
    }

    @Test
    void callersAreCountedSeparately() {
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.CALLER);
        for (int i = 0; i < 3; i++) {
            post(pipeline, Map.of("X-Caller", "ada"));
        }
        assertEquals(429, post(pipeline, Map.of("X-Caller", "ada")).status);
        assertEquals(200, post(pipeline, Map.of("X-Caller", "grace")).status);
        assertEquals(200, post(pipeline, Map.of()).status, "anonymous callers are counted by address");
    }

    @Test
    void addressesBehindATrustedProxyAreCountedSeparately() {
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.IP);
        for (int i = 0; i < 3; i++) {
            post(pipeline, Map.of("X-Forwarded-For", "203.0.113.7"));
        }
        assertEquals(429, post(pipeline, Map.of("X-Forwarded-For", "203.0.113.7")).status);
        assertEquals(200, post(pipeline, Map.of("X-Forwarded-For", "203.0.113.8")).status);
    }

    @Test
    void byRouteSharesOneCount() {
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.ROUTE);
        post(pipeline, Map.of("X-Caller", "a"));
        post(pipeline, Map.of("X-Caller", "b"));
        post(pipeline, Map.of("X-Caller", "c"));
        assertEquals(429, post(pipeline, Map.of("X-Caller", "d")).status);
    }

    @Test
    void theRateLimitRunsBeforeOtherInterceptors() {
        AtomicInteger inner = new AtomicInteger();
        // Listed first on the route, but the pipeline still runs the rate limit outside it.
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.IP, invocation -> {
            inner.incrementAndGet();
            return invocation.proceed();
        });
        for (int i = 0; i < 5; i++) {
            post(pipeline, Map.of());
        }
        assertEquals(3, inner.get());
    }

    @Test
    void anIdempotentReplayCarriesTheCurrentCounts() {
        IdempotencyStore responses = new InMemoryIdempotencyStore();
        HttpPipeline pipeline = pipeline(RateLimitInterceptor.By.IP,
            new IdempotencyInterceptor(() -> responses, true, Duration.ofHours(1)));
        post(pipeline, Map.of(IdempotencyInterceptor.HEADER, "k1"));
        FakeExchange replay = post(pipeline, Map.of(IdempotencyInterceptor.HEADER, "k1"));
        assertEquals("true", replay.headers.get(IdempotencyInterceptor.REPLAYED_HEADER));
        assertEquals("1", replay.headers.get("RateLimit-Remaining"));
    }

    @Test
    void retryAfterCoversBothWindows() {
        // 1 of 3 used in this window, 4 in the last: wait until enough of the last slides out.
        assertEquals(25_000, RateLimitInterceptor.retryAfterMillis(3, 1, 4, 20_000, 60_000));
        // Over the limit in this window: wait into the next one.
        assertEquals(40_000 + 20_000, RateLimitInterceptor.retryAfterMillis(3, 3, 0, 20_000, 60_000));
    }

    @Test
    void windowsAreDescribedForPeople() {
        assertEquals("second", RateLimitInterceptor.describe(Duration.ofSeconds(1)));
        assertEquals("90 seconds", RateLimitInterceptor.describe(Duration.ofSeconds(90)));
        assertEquals("minute", RateLimitInterceptor.describe(Duration.ofMinutes(1)));
        assertEquals("15 minutes", RateLimitInterceptor.describe(Duration.ofMinutes(15)));
        assertEquals("hour", RateLimitInterceptor.describe(Duration.ofHours(1)));
        assertEquals("day", RateLimitInterceptor.describe(Duration.ofDays(1)));
    }

    @Test
    void badSettingsAreRefused() {
        assertThrows(IllegalArgumentException.class,
            () -> new RateLimitInterceptor(() -> store, 0, Duration.ofMinutes(1), RateLimitInterceptor.By.IP));
        assertThrows(IllegalArgumentException.class,
            () -> new RateLimitInterceptor(() -> store, 1, Duration.ofMillis(500), RateLimitInterceptor.By.IP));
    }

    @Test
    void oldCountsAreSwept() {
        InMemoryRateLimitStore memory = new InMemoryRateLimitStore(clock);
        memory.hit("old", Duration.ofSeconds(1));
        now.addAndGet(10_000);
        for (int i = 0; i < 1024; i++) {
            memory.hit("new", Duration.ofSeconds(1));
        }
        assertEquals(1, memory.size());
    }
}
