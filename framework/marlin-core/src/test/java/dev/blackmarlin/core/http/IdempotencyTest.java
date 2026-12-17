package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class IdempotencyTest {

    private final AtomicInteger runs = new AtomicInteger();
    private IdempotencyStore store = new InMemoryIdempotencyStore();

    private HttpPipeline pipeline(boolean required, Handler handler, Interceptor... global) {
        // Stands in for an auth guard: the caller's id comes from a test header.
        Middleware caller = (ctx, next) -> {
            ctx.header("X-Caller").ifPresent(id -> ctx.attribute(Context.SUBJECT, id));
            next.run();
        };
        Interceptor idempotency = new IdempotencyInterceptor(() -> store, required, Duration.ofHours(24));
        Router router = new Router();
        router.add(new Route(HttpMethod.POST, "/payments", List.of(caller), List.of(idempotency), handler, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), new String[0], Map.of(), getClass().getClassLoader());
        return new HttpPipeline(router, List.of(), List.of(global), null, config, false);
    }

    private HttpPipeline pipeline() {
        return pipeline(true, ctx -> ctx.status(201).json(Map.of("payment", runs.incrementAndGet())));
    }

    private static FakeExchange post(HttpPipeline pipeline, Map<String, String> headers, String body) {
        FakeExchange exchange = new FakeExchange("POST", "/payments", headers, body);
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static FakeExchange post(HttpPipeline pipeline, String key, String body) {
        return post(pipeline, Map.of(IdempotencyInterceptor.HEADER, key), body);
    }

    @Test
    void aRetryGetsTheFirstResponseWithoutRunningAgain() {
        HttpPipeline pipeline = pipeline();
        FakeExchange first = post(pipeline, "key-1", "{\"amount\":100}");
        FakeExchange retry = post(pipeline, "key-1", "{\"amount\":100}");

        assertEquals(1, runs.get());
        assertEquals(201, retry.status);
        assertEquals(first.bodyText(), retry.bodyText());
        assertEquals("application/json", retry.headers.get("Content-Type"));
        assertEquals("true", retry.headers.get(IdempotencyInterceptor.REPLAYED_HEADER));
        assertNull(first.headers.get(IdempotencyInterceptor.REPLAYED_HEADER));
        assertNotEquals(first.headers.get("X-Request-Id"), retry.headers.get("X-Request-Id"),
            "the replay is a new request with its own id");
    }

    @Test
    void aDifferentKeyRunsAgain() {
        HttpPipeline pipeline = pipeline();
        post(pipeline, "key-1", "{}");
        post(pipeline, "key-2", "{}");
        assertEquals(2, runs.get());
    }

    @Test
    void reusingAKeyForADifferentRequestIs422() {
        HttpPipeline pipeline = pipeline();
        post(pipeline, "key-1", "{\"amount\":100}");
        FakeExchange reused = post(pipeline, "key-1", "{\"amount\":999}");

        assertEquals(422, reused.status);
        assertTrue(reused.bodyText().contains("was already used for a different request. Send a new key for a new"
            + " request."), reused.bodyText());
        assertEquals(1, runs.get());
    }

    @Test
    void aMissingKeyIs400WhenRequired() {
        FakeExchange response = post(pipeline(), Map.of(), "{}");
        assertEquals(400, response.status);
        assertTrue(response.bodyText().contains("This endpoint needs an Idempotency-Key header."), response.bodyText());
        assertEquals(0, runs.get());
    }

    @Test
    void withoutRequiredAMissingKeyJustRuns() {
        HttpPipeline pipeline = pipeline(false, ctx -> ctx.json(runs.incrementAndGet()));
        post(pipeline, Map.of(), "{}");
        post(pipeline, Map.of(), "{}");
        assertEquals(2, runs.get());
    }

    @Test
    void aMalformedKeyIs400() {
        assertEquals(400, post(pipeline(), "has spaces", "{}").status);
        assertEquals(400, post(pipeline(), "k".repeat(256), "{}").status);
    }

    @Test
    void aRetryWhileTheFirstIsRunningIs409() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpPipeline pipeline = pipeline(true, ctx -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            ctx.json(runs.incrementAndGet());
        });
        AtomicReference<FakeExchange> first = new AtomicReference<>();
        Thread slow = Thread.ofVirtual().start(() -> first.set(post(pipeline, "key-1", "{}")));
        assertTrue(started.await(5, TimeUnit.SECONDS));

        FakeExchange concurrent = post(pipeline, "key-1", "{}");
        release.countDown();
        slow.join();

        assertEquals(409, concurrent.status);
        assertEquals("1", concurrent.headers.get("Retry-After"));
        assertEquals(200, first.get().status);
        assertEquals(1, runs.get());
    }

    @Test
    void aFailedRequestCanBeRetriedWithTheSameKey() {
        HttpPipeline pipeline = pipeline(true, ctx -> {
            if (runs.incrementAndGet() == 1) {
                throw new IllegalStateException("bank timed out");
            }
            ctx.json("charged");
        });
        assertEquals(500, post(pipeline, "key-1", "{}").status);
        FakeExchange retry = post(pipeline, "key-1", "{}");
        assertEquals(200, retry.status);
        assertEquals("\"charged\"", retry.bodyText());
        assertEquals(2, runs.get());
    }

    @Test
    void a5xxResponseIsNotStored() {
        HttpPipeline pipeline = pipeline(true, ctx -> ctx.status(runs.incrementAndGet() == 1 ? 503 : 200).json("x"));
        assertEquals(503, post(pipeline, "key-1", "{}").status);
        assertEquals(200, post(pipeline, "key-1", "{}").status);
    }

    @Test
    void keysAreScopedByCaller() {
        HttpPipeline pipeline = pipeline();
        FakeExchange ada = post(pipeline, Map.of(IdempotencyInterceptor.HEADER, "key-1", "X-Caller", "ada"), "{}");
        FakeExchange bob = post(pipeline, Map.of(IdempotencyInterceptor.HEADER, "key-1", "X-Caller", "bob"), "{}");

        assertEquals(201, bob.status, "bob's request runs; it neither replays ada's nor clashes with it");
        assertNotEquals(ada.bodyText(), bob.bodyText());
        assertEquals(2, runs.get());
    }

    @Test
    void theStoredResponseIsTheFinalOneAfterOtherInterceptors() {
        Interceptor envelope = invocation -> Map.of("data", invocation.proceed());
        HttpPipeline pipeline = pipeline(true, ctx -> ctx.json(runs.incrementAndGet()), envelope);
        FakeExchange first = post(pipeline, "key-1", "{}");
        FakeExchange retry = post(pipeline, "key-1", "{}");

        assertEquals("{\"data\":1}", first.bodyText());
        assertEquals("{\"data\":1}", retry.bodyText(), "the replay isn't wrapped twice");
    }

    @Test
    void noContentIsReplayedAsNoContent() {
        HttpPipeline pipeline = pipeline(true, ctx -> runs.incrementAndGet());
        assertEquals(204, post(pipeline, "key-1", "{}").status);
        FakeExchange retry = post(pipeline, "key-1", "{}");
        assertEquals(204, retry.status);
        assertEquals("true", retry.headers.get(IdempotencyInterceptor.REPLAYED_HEADER));
        assertEquals(1, runs.get());
    }

    @Test
    void responsesExpireAfterTheirTtl() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-17T10:00:00Z"));
        store = new InMemoryIdempotencyStore(new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        });
        HttpPipeline pipeline = pipeline();
        post(pipeline, "key-1", "{}");
        now.set(now.get().plus(Duration.ofHours(23)));
        post(pipeline, "key-1", "{}");
        assertEquals(1, runs.get(), "still stored after 23 hours");
        now.set(now.get().plus(Duration.ofHours(2)));
        post(pipeline, "key-1", "{}");
        assertEquals(2, runs.get(), "expired after 24 hours");
    }
}
