package dev.blackmarlin.dev;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.metrics.MetricFamily;
import dev.blackmarlin.core.metrics.Timer;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * What the Dev UI's Overview and Modules sections show: totals since the app started, read from
 * the app's metrics, and the modules the processor recorded.
 */
final class DevOverview {

    private static final String METADATA = "META-INF/marlin/marlin-metadata.json";

    private DevOverview() {
    }

    /** Requests, routes, calls out, pools and JVM figures since start. */
    static Map<String, Object> overview(MarlinApp app) {
        Map<String, MetricFamily> families = new LinkedHashMap<>();
        app.metrics().collect().forEach(f -> families.put(f.name(), f));

        Map<String, Row> routes = new TreeMap<>();
        Row all = new Row(null);
        for (MetricFamily.Series s : series(families, "http.server.requests")) {
            String key = s.tags().get("method") + " " + s.tags().get("route");
            boolean error = "5xx".equals(s.tags().get("status"));
            routes.computeIfAbsent(key, k -> new Row(s.tags())).add(s.timer(), error);
            all.add(s.timer(), error);
        }
        Map<String, Row> calls = new TreeMap<>();
        for (MetricFamily.Series s : series(families, "http.client.requests")) {
            String status = s.tags().get("status");
            boolean error = "5xx".equals(status) || "error".equals(status);
            calls.computeIfAbsent(s.tags().get("client"), k -> new Row(s.tags())).add(s.timer(), error);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uptimeSeconds", app.uptime().toSeconds());
        out.put("requests", all.toMap(Map.of()));
        out.put("routes", routes.values().stream()
            .sorted(Comparator.comparingLong((Row r) -> r.time.count()).reversed())
            .map(r -> r.toMap(Map.of("method", r.tags.get("method"), "route", r.tags.get("route"))))
            .toList());
        out.put("calls", calls.values().stream()
            .map(r -> r.toMap(Map.of("client", r.tags.get("client"))))
            .toList());
        out.put("pools", pools(families));
        out.put("jvm", jvm(families));
        return out;
    }

    /** Every module the processor recorded, from each {@code marlin-metadata.json} on the classpath. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> modules(ClassLoader loader) {
        List<Map<String, Object>> modules = new ArrayList<>();
        for (Object m : listed(loader, "modules")) {
            if (m instanceof Map<?, ?> module) {
                modules.add((Map<String, Object>) module);
            }
        }
        modules.sort(Comparator.comparing(m -> String.valueOf(m.get("name"))));
        return modules;
    }

    /**
     * The exceptions each route declares and what they answer (ADR 0051), by the route's handler,
     * such as {@code shop.Orders#find}. Routes that declare none aren't listed.
     */
    static Map<String, Object> routeErrors(ClassLoader loader) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Object r : listed(loader, "routes")) {
            if (r instanceof Map<?, ?> route && route.get("handler") instanceof String handler
                && route.get("errors") instanceof List<?> errors && !errors.isEmpty()) {
                out.put(handler, errors);
            }
        }
        return out;
    }

    /**
     * Who may call each route, by handler: the summary the processor wrote, with "(app default)"
     * when the route relies on the root module's {@code @Authenticated} (ADR 0034).
     */
    static Map<String, String> routeAccess(ClassLoader loader) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Object r : listed(loader, "routes")) {
            if (r instanceof Map<?, ?> route && route.get("handler") instanceof String handler
                && route.get("access") instanceof Map<?, ?> access && access.get("summary") instanceof String summary) {
                out.put(handler, summary + ("app default".equals(access.get("from")) ? " (app default)" : ""));
            }
        }
        return out;
    }

    /** The {@code key} list of every {@code marlin-metadata.json} on the classpath, joined. */
    private static List<Object> listed(ClassLoader loader, String key) {
        List<Object> out = new ArrayList<>();
        try {
            Enumeration<URL> files = loader.getResources(METADATA);
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    Object parsed = Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    if (parsed instanceof Map<?, ?> map && map.get(key) instanceof List<?> list) {
                        out.addAll(list);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't read " + METADATA + ": " + e.getMessage()
                + ". Rebuild the app so the processor writes it again.", e);
        }
        return out;
    }

    private static List<MetricFamily.Series> series(Map<String, MetricFamily> families, String name) {
        MetricFamily f = families.get(name);
        return f == null ? List.of() : f.series();
    }

    private static List<Map<String, Object>> pools(Map<String, MetricFamily> families) {
        Map<String, Map<String, Object>> pools = new TreeMap<>();
        for (String gauge : List.of("size", "active", "idle", "pending")) {
            for (MetricFamily.Series s : series(families, "db.pool." + gauge)) {
                pools.computeIfAbsent(s.tags().get("pool"), p -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("pool", p);
                    return row;
                }).put(gauge, number(s.value()));
            }
        }
        for (MetricFamily.Series s : series(families, "db.pool.wait")) {
            Map<String, Object> row = pools.get(s.tags().get("pool"));
            if (row != null && s.timer() != null) {
                row.put("waits", s.timer().count());
                row.put("waitP95Ms", ms(s.timer().percentile(0.95)));
            }
        }
        return List.copyOf(pools.values());
    }

    private static Map<String, Object> jvm(Map<String, MetricFamily> families) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("heapUsed", value(families, "jvm.memory.used", "area", "heap"));
        out.put("heapMax", value(families, "jvm.memory.max", "area", "heap"));
        out.put("threads", value(families, "jvm.threads.live", null, null));
        out.put("cpu", value(families, "process.cpu.usage", null, null));
        out.put("processors", value(families, "process.cpu.count", null, null));
        out.put("classes", value(families, "jvm.classes.loaded", null, null));
        double collections = 0;
        double gcSeconds = 0;
        for (MetricFamily.Series s : series(families, "jvm.gc.collections")) {
            collections += s.value();
        }
        for (MetricFamily.Series s : series(families, "jvm.gc.time")) {
            gcSeconds += s.value();
        }
        out.put("gcCollections", (long) collections);
        out.put("gcSeconds", gcSeconds);
        return out;
    }

    private static Object value(Map<String, MetricFamily> families, String name, String tag, String tagValue) {
        for (MetricFamily.Series s : series(families, name)) {
            if (tag == null || tagValue.equals(s.tags().get(tag))) {
                return number(s.value());
            }
        }
        return null;
    }

    /** JSON has no NaN: a gauge that couldn't be read is null. */
    private static Object number(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return null;
        }
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? (Object) (long) v : (Object) v;
    }

    private static Object ms(double seconds) {
        return Double.isNaN(seconds) ? null : Math.round(seconds * 10_000) / 10.0;
    }

    /** One route's or client's timer, summed over statuses. */
    private static final class Row {
        final Map<String, String> tags;
        Timer.Snapshot time = Timer.Snapshot.empty();
        long errors;

        Row(Map<String, String> tags) {
            this.tags = tags;
        }

        void add(Timer.Snapshot t, boolean error) {
            if (t == null) {
                return;
            }
            time = time.plus(t);
            if (error) {
                errors += t.count();
            }
        }

        Map<String, Object> toMap(Map<String, String> labels) {
            Map<String, Object> out = new LinkedHashMap<>(labels);
            out.put("count", time.count());
            out.put("errors", errors);
            out.put("meanMs", time.count() == 0 ? null : ms(time.meanSeconds()));
            out.put("p95Ms", time.count() == 0 ? null : ms(time.percentile(0.95)));
            return out;
        }
    }
}
