package dev.blackmarlin.core;

import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * {@code /health/live}, {@code /health/ready} and {@code /health}:
 *
 * <ul>
 *   <li>live: 200 while the process can answer. It runs no checks, so an orchestrator doesn't
 *       restart the app because a database is slow.</li>
 *   <li>ready: 200 when the app has started, isn't shutting down and every check is up; 503
 *       otherwise. Load balancers send traffic only to ready instances.</li>
 *   <li>{@code /health}: the same as ready, for tools that expect one endpoint.</li>
 * </ul>
 */
final class HealthRoutes {

    private final Supplier<MarlinApp.State> state;
    private final Supplier<List<HealthCheck>> checks;
    private final Duration timeout;
    private final boolean details;
    /**
     * Checks still running, possibly from an earlier request that timed out. A check never runs
     * twice at once, so a hung dependency can't pile up threads (or pooled connections) probe
     * after probe.
     */
    private final java.util.Set<HealthCheck> running =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    HealthRoutes(Supplier<MarlinApp.State> state, Supplier<List<HealthCheck>> checks, Duration timeout, boolean details) {
        this.state = state;
        this.checks = checks;
        this.timeout = timeout;
        this.details = details;
    }

    void register(MarlinApp app) {
        app.internalRoute(HttpMethod.GET, "/health/live", this::live, "marlin-core#health.live");
        app.internalRoute(HttpMethod.GET, "/health/ready", this::ready, "marlin-core#health.ready");
        app.internalRoute(HttpMethod.GET, "/health", this::ready, "marlin-core#health");
    }

    private void live(Context ctx) {
        ctx.attribute(Context.QUIET, true);
        ctx.header("Cache-Control", "no-store");
        ctx.json(Map.of("status", "UP"));
    }

    private void ready(Context ctx) {
        ctx.attribute(Context.QUIET, true);
        Map<String, Object> body = report();
        boolean up = "UP".equals(body.get("status"));
        ctx.status(up ? 200 : 503).header("Cache-Control", "no-store");
        ctx.json(body);
    }

    /** What /health/ready answers: UP only when the app is ready and every check is up. */
    Map<String, Object> report() {
        Map<String, Object> results = run();
        MarlinApp.State now = state.get();
        boolean up = now == MarlinApp.State.READY
            && results.values().stream().allMatch(r -> "UP".equals(((Map<?, ?>) r).get("status")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", up ? "UP" : "DOWN");
        if (now != MarlinApp.State.READY) {
            body.put("reason", now == MarlinApp.State.STOPPING ? "shutting down" : "starting");
        }
        if (!results.isEmpty()) {
            body.put("checks", results);
        }
        return body;
    }

    /** Runs every check on its own virtual thread; a check over the timeout is down. */
    Map<String, Object> run() {
        List<HealthCheck> all = checks.get();
        Map<String, Object> results = new LinkedHashMap<>();
        if (all.isEmpty()) {
            return results;
        }
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<Future<Map<String, Object>>> running = new ArrayList<>();
            for (HealthCheck check : all) {
                running.add(executor.submit(() -> runOne(check)));
            }
            long deadline = System.nanoTime() + timeout.toNanos();
            for (int i = 0; i < all.size(); i++) {
                Map<String, Object> result;
                try {
                    result = running.get(i).get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    result = down("timed out after " + human(timeout));
                } catch (ExecutionException e) {
                    result = down(describe(e.getCause()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    result = down("interrupted");
                }
                results.put(uniqueName(results, all.get(i).name()), result);
            }
        } finally {
            // Don't wait for checks past the timeout: interrupt them and answer now.
            executor.shutdownNow();
        }
        return results;
    }

    private Map<String, Object> runOne(HealthCheck check) {
        if (!running.add(check)) {
            return down("the previous check hasn't finished");
        }
        long start = System.nanoTime();
        Health health;
        try {
            health = check.check();
            if (health == null) {
                health = Health.down(check.getClass().getSimpleName() + ".check() returned null");
            }
        } catch (Exception e) {
            health = Health.down(describe(e));
        } finally {
            running.remove(check);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", health.status().name());
        if (details) {
            result.put("durationMs", (System.nanoTime() - start) / 1_000_000);
            result.putAll(health.details());
        }
        return result;
    }

    private Map<String, Object> down(String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "DOWN");
        if (details) {
            result.put("reason", reason);
        }
        return result;
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    private static String uniqueName(Map<String, Object> taken, String name) {
        String candidate = name;
        for (int i = 2; taken.containsKey(candidate); i++) {
            candidate = name + i;
        }
        return candidate;
    }

    private static String human(Duration d) {
        long ms = d.toMillis();
        return ms % 1000 == 0 ? ms / 1000 + " s" : String.format(Locale.ROOT, "%d ms", ms);
    }
}
