package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.http.HttpMethod;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** /health, /health/live, /health/ready and graceful shutdown, on the real JDK engine. */
class HealthAndShutdownTest {

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<RunningApp> started = new ArrayList<>();

    @AfterEach
    void stopAll() {
        started.forEach(RunningApp::stop);
    }

    private static MarlinApp app(String... args) {
        List<String> all = new ArrayList<>(List.of("--marlin.server.port=0", "--marlin.server.host=127.0.0.1"));
        all.addAll(List.of(args));
        Config config = Config.load(Path.of("."), all.toArray(String[]::new), Map.of(), HealthAndShutdownTest.class.getClassLoader());
        return new MarlinApp(config);
    }

    private RunningApp listen(MarlinApp app) {
        RunningApp running = app.listen();
        started.add(running);
        return running;
    }

    private HttpResponse<String> get(RunningApp app, String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(app.url() + path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    record Fixed(String name, Health result) implements HealthCheck {
        @Override
        public Health check() {
            return result;
        }
    }

    static final class SlowHealth implements HealthCheck {
        @Override
        public Health check() throws Exception {
            Thread.sleep(5_000);
            return Health.up();
        }
    }

    /** Ignores interrupts, like a JDBC call blocked on the network. */
    static final class StubbornHealth implements HealthCheck {
        @Override
        public Health check() {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (System.nanoTime() < end) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    // keeps going
                }
            }
            return Health.up();
        }
    }

    @Test
    void liveAndReadyAreUpWithoutChecks() throws Exception {
        RunningApp app = listen(app());
        assertEquals(200, get(app, "/health/live").statusCode());
        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals(200, ready.statusCode());
        assertEquals("{\"status\":\"UP\"}", ready.body());
        assertEquals("no-store", ready.headers().firstValue("Cache-Control").orElse(""));
        assertEquals(200, get(app, "/health").statusCode());
    }

    @Test
    void aDownCheckFailsReadinessButNotLiveness() throws Exception {
        MarlinApp marlin = app("--marlin.health.details=true");
        marlin.container().register(Fixed.class, new Fixed("broker", Health.down("broker unreachable")));
        marlin.container().register(Object.class, new Fixed("cache", Health.up().with("entries", 3)));
        RunningApp app = listen(marlin);

        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals(503, ready.statusCode());
        assertTrue(ready.body().startsWith("{\"status\":\"DOWN\",\"checks\":{"), ready.body());
        assertTrue(ready.body().contains("\"broker\":{\"status\":\"DOWN\",\"durationMs\":"), ready.body());
        assertTrue(ready.body().contains("\"reason\":\"broker unreachable\""), ready.body());
        assertTrue(ready.body().contains("\"entries\":3"), ready.body());
        assertEquals(503, get(app, "/health").statusCode());
        assertEquals(200, get(app, "/health/live").statusCode());
    }

    @Test
    void detailsAreHiddenOutsideDevAndTest() throws Exception {
        MarlinApp marlin = app();
        marlin.container().register(Fixed.class, new Fixed("broker", Health.down("secret host db-7.internal")));
        RunningApp app = listen(marlin);
        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals("{\"status\":\"DOWN\",\"checks\":{\"broker\":{\"status\":\"DOWN\"}}}", ready.body());
    }

    @Test
    void aSlowCheckIsDownAfterTheTimeout() throws Exception {
        MarlinApp marlin = app("--marlin.health.details=true", "--marlin.health.timeout=200ms");
        marlin.container().register(SlowHealth.class, new SlowHealth());
        RunningApp app = listen(marlin);
        long start = System.nanoTime();
        HttpResponse<String> ready = get(app, "/health/ready");
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2), "answered without waiting for the check");
        assertEquals(503, ready.statusCode());
        assertTrue(ready.body().contains("\"slow\":{\"status\":\"DOWN\",\"reason\":\"timed out after 200 ms\"}"), ready.body());
    }

    @Test
    void aCheckThatIsStillRunningIsntStartedAgain() throws Exception {
        MarlinApp marlin = app("--marlin.health.details=true", "--marlin.health.timeout=200ms");
        marlin.container().register(StubbornHealth.class, new StubbornHealth());
        RunningApp app = listen(marlin);
        get(app, "/health/ready");
        HttpResponse<String> again = get(app, "/health/ready");
        assertTrue(again.body().contains("\"stubborn\":{\"status\":\"DOWN\",\"reason\":\"the previous check hasn't finished\"}"),
            again.body());
    }

    @Test
    void shutdownFinishesRequestsInProgressBeforeStoppingProviders() throws Exception {
        MarlinApp marlin = app("--marlin.server.shutdown-grace=5s");
        CountDownLatch handling = new CountDownLatch(1);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        marlin.route(HttpMethod.GET, "/slow", List.of(), ctx -> {
            handling.countDown();
            Thread.sleep(600);
            events.add("request finished");
            ctx.text("done");
        }, "test#slow");
        marlin.container().register(Lifecycle.class, new Lifecycle() {
            @Override
            public void onStop() {
                events.add("provider stopped");
            }
        });
        RunningApp app = listen(marlin);

        CompletableFuture<HttpResponse<String>> slow = http.sendAsync(
            HttpRequest.newBuilder(URI.create(app.url() + "/slow")).build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(handling.await(5, TimeUnit.SECONDS));
        app.stop();

        HttpResponse<String> response = slow.get(5, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("done", response.body());
        assertEquals(List.of("request finished", "provider stopped"), events);
        assertFalse(marlin.ready());
    }

    @Test
    void readinessGoesDownWhileDraining() throws Exception {
        MarlinApp marlin = app("--marlin.server.drain-delay=800ms");
        RunningApp app = listen(marlin);
        assertTrue(marlin.ready());
        Thread stopper = Thread.ofVirtual().start(app::stop);
        Thread.sleep(200);
        HttpResponse<String> ready = get(app, "/health/ready");
        assertEquals(503, ready.statusCode());
        assertEquals("{\"status\":\"DOWN\",\"reason\":\"shutting down\"}", ready.body());
        assertEquals(200, get(app, "/health/live").statusCode());
        stopper.join();
    }

    @Test
    void startupTasksRunBeforeListeningAndCanStopTheStart() {
        List<String> ran = new ArrayList<>();
        MarlinApp ok = app();
        ok.beforeListen("first", () -> ran.add("first")).beforeListen("second", () -> ran.add("second"));
        listen(ok);
        assertEquals(List.of("first", "second"), ran);

        MarlinApp failing = app();
        failing.beforeListen("migrations", () -> {
            throw new IllegalStateException("Migrations failed. Start the database.");
        });
        IllegalStateException e = assertThrows(IllegalStateException.class, failing::listen);
        assertEquals("Migrations failed. Start the database.", e.getMessage());

        MarlinApp checked = app();
        checked.beforeListen("warm-up", () -> {
            throw new java.io.IOException("cache file missing");
        });
        e = assertThrows(IllegalStateException.class, checked::listen);
        assertEquals("Startup task 'warm-up' failed: cache file missing", e.getMessage());
    }
}
