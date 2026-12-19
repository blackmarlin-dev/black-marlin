package dev.blackmarlin.ops;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.metrics.MetricFamily;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.metrics.Timer;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Reads the app's metrics every 5 seconds and keeps 15 minutes of them, so the ops view opens
 * with recent history. Tables (routes, pools, calls out) cover the last 5 minutes.
 */
public final class OpsSampler implements Lifecycle {

    /** How often a sample is taken. */
    public static final Duration EVERY = Duration.ofSeconds(5);
    /** Samples kept: 15 minutes. */
    static final int KEEP = 180;
    /** Totals kept for tables, one every 30 seconds: a window of about 5 minutes. */
    private static final int WINDOW_MARKS = 11;
    private static final int MARK_EVERY = 6;
    /** Health checks can hit the database; they run at most this often. */
    private static final long HEALTH_EVERY_NANOS = 15_000_000_000L;

    private final MarlinApp app;
    private final Metrics metrics;
    private final Clock clock;
    private final Deque<Map<String, Object>> samples = new ArrayDeque<>();
    private final Deque<Totals> marks = new ArrayDeque<>();
    private Totals previous;
    private int taken;
    private ScheduledExecutorService timer;
    private volatile Map<String, Object> health = Map.of("status", "UNKNOWN");
    private volatile long healthAt;

    /** One series: a metric's name and tag values. */
    private record Key(String name, Map<String, String> tags) {
    }

    /** Cumulative counts at one moment, which samples and tables are differences of. */
    private record Totals(long at, Map<Key, Timer.Snapshot> timers, Map<Key, Double> counters, double gcSeconds,
                          double cpuSeconds) {

        Timer.Snapshot timer(Key key) {
            return timers.getOrDefault(key, Timer.Snapshot.empty());
        }
    }

    /**
     * @param app   the app whose metrics and health are read
     * @param clock for timestamps
     */
    public OpsSampler(MarlinApp app, Clock clock) {
        this.app = app;
        this.metrics = app.metrics();
        this.clock = clock;
    }

    @Override
    public synchronized void onStart() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("marlin-ops-sampler").factory());
        timer.scheduleAtFixedRate(() -> {
            try {
                sample();
            } catch (RuntimeException e) {
                System.getLogger("dev.blackmarlin.ops").log(System.Logger.Level.WARNING, "The ops view couldn't read the metrics: " + e);
            }
        }, 0, EVERY.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void onStop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- sampling

    /** Takes one sample now; the timer calls this every 5 seconds. */
    synchronized void sample() {
        List<MetricFamily> families = metrics.collect();
        Totals now = totals(families);
        if (previous != null) {
            samples.addLast(point(families, now, previous));
            while (samples.size() > KEEP) {
                samples.removeFirst();
            }
        }
        if (taken++ % MARK_EVERY == 0) {
            marks.addLast(now);
            while (marks.size() > WINDOW_MARKS) {
                marks.removeFirst();
            }
        }
        previous = now;
    }

    private Totals totals(List<MetricFamily> families) {
        Map<Key, Timer.Snapshot> timers = new LinkedHashMap<>();
        Map<Key, Double> counters = new LinkedHashMap<>();
        double gc = 0;
        double cpu = 0;
        for (MetricFamily f : families) {
            for (MetricFamily.Series s : f.series()) {
                Key key = new Key(f.name(), s.tags());
                switch (f.type()) {
                    case TIMER -> timers.put(key, s.timer());
                    case COUNTER -> counters.put(key, s.value());
                    case GAUGE -> {
                        if (f.name().equals("jvm.gc.time")) {
                            gc += finite(s.value());
                        } else if (f.name().equals("process.cpu.time")) {
                            cpu = finite(s.value());
                        }
                    }
                }
            }
        }
        return new Totals(clock.millis(), timers, counters, gc, cpu);
    }

    /** One point of the charts: the 5 seconds since the last sample, and gauges as they are now. */
    private Map<String, Object> point(List<MetricFamily> families, Totals now, Totals before) {
        double seconds = Math.max(0.001, (now.at() - before.at()) / 1000.0);
        Timer.Snapshot all = Timer.Snapshot.empty();
        Timer.Snapshot errors = Timer.Snapshot.empty();
        for (Map.Entry<Key, Timer.Snapshot> e : now.timers().entrySet()) {
            if (!e.getKey().name().equals("http.server.requests")) {
                continue;
            }
            Timer.Snapshot window = e.getValue().minus(before.timer(e.getKey()));
            all = all.plus(window);
            if ("5xx".equals(e.getKey().tags().get("status"))) {
                errors = errors.plus(window);
            }
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("t", now.at());
        p.put("rps", round(all.count() / seconds));
        p.put("errorRate", all.count() == 0 ? 0 : round((double) errors.count() / all.count()));
        p.put("p50", ms(all.percentile(0.5)));
        p.put("p95", ms(all.percentile(0.95)));
        p.put("p99", ms(all.percentile(0.99)));
        p.put("heapUsed", gauge(families, "jvm.memory.used", t -> "heap".equals(t.get("area"))));
        p.put("heapMax", gauge(families, "jvm.memory.max", t -> "heap".equals(t.get("area"))));
        p.put("heapAfterGc", gauge(families, "jvm.memory.used_after_gc", t -> true));
        p.put("gcPercent", round(100 * Math.max(0, now.gcSeconds() - before.gcSeconds()) / seconds));
        p.put("cpu", round(Math.max(0, gauge(families, "process.cpu.usage", t -> true))));
        p.put("threads", gauge(families, "jvm.threads.live", t -> true));
        p.put("inFlight", gauge(families, "http.server.active_requests", t -> true));
        p.put("dbActive", gauge(families, "db.pool.active", t -> true));
        p.put("dbPending", gauge(families, "db.pool.pending", t -> true));
        return p;
    }

    // ---------------------------------------------------------------- the snapshot

    /**
     * What the ops view shows.
     *
     * @param history whether to include the samples (the page asks once, then follows along)
     * @return JSON-ready maps and lists
     */
    public synchronized Map<String, Object> snapshot(boolean history) {
        List<MetricFamily> families = metrics.collect();
        Totals now = totals(families);
        Totals since = marks.isEmpty() ? null : marks.peekFirst();
        double window = since == null ? 0 : Math.max(0.001, (now.at() - since.at()) / 1000.0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instance", instance());
        out.put("windowSeconds", Math.round(window));
        out.put("everySeconds", EVERY.toSeconds());
        out.put("latest", samples.isEmpty() ? null : samples.peekLast());
        if (history) {
            out.put("history", List.copyOf(samples));
        }
        out.put("routes", timed(now, since, window, "http.server.requests", t -> t.get("method") + " " + t.get("route"), "5xx"));
        out.put("calls", timed(now, since, window, "http.client.requests", t -> t.get("client"), "5xx", "error"));
        out.put("pools", pools(families, now, since));
        out.put("queues", queues(families, now, since, window));
        out.put("caches", caches(now, since));
        out.put("jobs", jobs(now));
        out.put("health", health());
        return out;
    }

    private Map<String, Object> instance() {
        Map<String, Object> i = new LinkedHashMap<>();
        i.put("marlin", Marlin.VERSION);
        i.put("java", Runtime.version().toString());
        i.put("profiles", app.config().profiles());
        i.put("uptimeSeconds", app.uptime().toSeconds());
        i.put("pid", ProcessHandle.current().pid());
        String host = System.getenv("HOSTNAME");
        i.put("host", host == null || host.isBlank() ? null : host);
        i.put("processors", Runtime.getRuntime().availableProcessors());
        app.container().find(dev.blackmarlin.core.config.ConfigReloader.class).ifPresent(r -> i.put("configVersion", r.version()));
        return i;
    }

    /** Requests or calls over the window, grouped by {@code group}: rate, errors and percentiles. */
    private static List<Map<String, Object>> timed(Totals now, Totals since, double window, String metric,
                                                   java.util.function.Function<Map<String, String>, String> group,
                                                   String... failing) {
        Map<String, Timer.Snapshot> all = new TreeMap<>();
        Map<String, Long> failed = new TreeMap<>();
        for (Map.Entry<Key, Timer.Snapshot> e : now.timers().entrySet()) {
            if (!e.getKey().name().equals(metric)) {
                continue;
            }
            Map<String, String> tags = e.getKey().tags();
            Timer.Snapshot w = since == null ? e.getValue() : e.getValue().minus(since.timer(e.getKey()));
            String key = group.apply(tags);
            all.merge(key, w, Timer.Snapshot::plus);
            boolean bad = List.of(failing).contains(tags.get("status"));
            failed.merge(key, bad ? w.count() : 0, Long::sum);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        all.forEach((key, w) -> {
            if (w.count() == 0) {
                return;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", key);
            row.put("count", w.count());
            row.put("rate", window == 0 ? null : round(w.count() / window));
            row.put("errors", failed.getOrDefault(key, 0L));
            row.put("p50", ms(w.percentile(0.5)));
            row.put("p95", ms(w.percentile(0.95)));
            row.put("p99", ms(w.percentile(0.99)));
            row.put("totalSeconds", round(w.sumSeconds()));
            rows.add(row);
        });
        rows.sort(Comparator.comparingDouble((Map<String, Object> r) -> (double) r.get("totalSeconds")).reversed());
        return rows;
    }

    private static List<Map<String, Object>> pools(List<MetricFamily> families, Totals now, Totals since) {
        Map<String, Map<String, Object>> pools = new TreeMap<>();
        for (MetricFamily f : families) {
            if (!f.name().startsWith("db.pool.") || f.type() != MetricFamily.Type.GAUGE) {
                continue;
            }
            for (MetricFamily.Series s : f.series()) {
                pools.computeIfAbsent(s.tags().get("pool"), k -> new LinkedHashMap<>(Map.of("name", k)))
                    .put(f.name().substring("db.pool.".length()), s.value());
            }
        }
        pools.forEach((name, row) -> {
            Key key = new Key("db.pool.wait", Map.of("pool", name));
            Timer.Snapshot w = now.timers().get(key);
            if (w != null && since != null) {
                w = w.minus(since.timer(key));
            }
            row.put("waitP95", w == null ? null : ms(w.percentile(0.95)));
        });
        return List.copyOf(pools.values());
    }

    private static List<Map<String, Object>> queues(List<MetricFamily> families, Totals now, Totals since, double window) {
        Map<String, Map<String, Object>> queues = new TreeMap<>();
        for (MetricFamily f : families) {
            if (!f.name().equals("queue.jobs")) {
                continue;
            }
            for (MetricFamily.Series s : f.series()) {
                queues.computeIfAbsent(s.tags().get("queue"), k -> new LinkedHashMap<>(Map.of("name", k)))
                    .put(s.tags().get("state"), s.value());
            }
        }
        queues.forEach((name, row) -> {
            for (String outcome : List.of("completed", "retried", "failed")) {
                Map<String, String> tags = new LinkedHashMap<>();
                tags.put("queue", name);
                tags.put("outcome", outcome);
                Key key = new Key("queue.job.runs", tags);
                Timer.Snapshot w = now.timers().get(key);
                if (w != null && since != null) {
                    w = w.minus(since.timer(key));
                }
                row.put("ran" + Character.toUpperCase(outcome.charAt(0)) + outcome.substring(1), w == null ? 0 : w.count());
            }
        });
        return List.copyOf(queues.values());
    }

    private static List<Map<String, Object>> caches(Totals now, Totals since) {
        Map<String, Map<String, Object>> caches = new TreeMap<>();
        for (Map.Entry<Key, Double> e : now.counters().entrySet()) {
            if (!e.getKey().name().equals("cache.gets")) {
                continue;
            }
            Map<String, String> tags = e.getKey().tags();
            double value = e.getValue() - (since == null ? 0 : since.counters().getOrDefault(e.getKey(), 0.0));
            caches.computeIfAbsent(tags.get("cache"), k -> new LinkedHashMap<>(Map.of("name", k)))
                .merge(tags.get("result") + "s", Math.max(0, value), (a, b) -> (double) a + (double) b);
        }
        caches.values().forEach(row -> {
            double hits = (double) row.getOrDefault("hits", 0.0);
            double misses = (double) row.getOrDefault("misses", 0.0);
            row.put("hitRatio", hits + misses == 0 ? null : round(hits / (hits + misses)));
        });
        return List.copyOf(caches.values());
    }

    private static List<Map<String, Object>> jobs(Totals now) {
        Map<String, Map<String, Object>> jobs = new TreeMap<>();
        for (Map.Entry<Key, Double> e : now.counters().entrySet()) {
            String name = e.getKey().name();
            if (name.startsWith("scheduler.")) {
                jobs.computeIfAbsent(e.getKey().tags().get("job"), k -> new LinkedHashMap<>(Map.of("name", k)))
                    .put(name.substring("scheduler.".length()), e.getValue());
            }
        }
        return List.copyOf(jobs.values());
    }

    private Map<String, Object> health() {
        long now = System.nanoTime();
        if (healthAt == 0 || now - healthAt > HEALTH_EVERY_NANOS) {
            healthAt = now;
            health = app.health();
        }
        return health;
    }

    // ---------------------------------------------------------------- helpers

    private static double gauge(List<MetricFamily> families, String name, Predicate<Map<String, String>> which) {
        double total = 0;
        for (MetricFamily f : families) {
            if (f.name().equals(name)) {
                for (MetricFamily.Series s : f.series()) {
                    if (which.test(s.tags())) {
                        total += finite(s.value());
                    }
                }
            }
        }
        return total;
    }

    private static double finite(double v) {
        return Double.isFinite(v) ? v : 0;
    }

    private static double ms(double seconds) {
        return Math.round(seconds * 10_000) / 10.0;
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
