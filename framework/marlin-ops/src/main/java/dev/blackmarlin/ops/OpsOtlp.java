package dev.blackmarlin.ops;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.metrics.MetricFamily;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.metrics.Timer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pushes the app's metrics to an OpenTelemetry endpoint as OTLP/HTTP JSON, every
 * {@code marlin.ops.otlp.interval} (60 seconds), and once more when the app stops. Counters go as
 * cumulative sums, gauges as gauges and timers as histograms with the timer's buckets.
 *
 * <p>The values of {@code marlin.ops.otlp.headers.*} are sent with every push, for a hosted
 * backend's API key, and are never logged.
 */
final class OpsOtlp implements Lifecycle {

    /** How often metrics are pushed unless {@code marlin.ops.otlp.interval} says otherwise. */
    static final Duration INTERVAL = Duration.ofSeconds(60);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.ops");

    private final Metrics metrics;
    private final URI endpoint;
    private final Duration interval;
    private final Map<String, String> headers;
    private final List<Map<String, Object>> resource;
    private final Clock clock;
    private final long startNanos;
    private final HttpClient http;
    private final Object lifecycle = new Object();
    private ScheduledExecutorService timer;
    private boolean failing;

    OpsOtlp(Metrics metrics, URI endpoint, Duration interval, Map<String, String> headers,
            Map<String, String> resource, Clock clock, Instant started) {
        this.metrics = metrics;
        this.endpoint = endpoint;
        this.interval = interval;
        this.headers = Map.copyOf(headers);
        this.resource = attributes(resource);
        this.clock = clock;
        this.startNanos = nanos(started);
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    /**
     * The exporter {@code marlin.ops.otlp.*} describes, or empty when no endpoint is set.
     *
     * @throws ConfigException when the endpoint, interval or a header can't be used
     */
    static Optional<OpsOtlp> fromConfig(MarlinApp app) {
        Config.markSecret("marlin.ops.otlp.headers");
        Config config = app.config();
        String raw = config.getString("marlin.ops.otlp.endpoint", "").strip();
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        URI endpoint = endpoint(raw);
        Duration interval = config.getDuration("marlin.ops.otlp.interval", INTERVAL);
        if (interval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new ConfigException("marlin.ops.otlp.interval is " + interval + ". Set it to PT1S or more, such as PT60S.");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        String prefix = "marlin.ops.otlp.headers.";
        for (String key : config.sources().keySet()) {
            if (key.startsWith(prefix)) {
                String name = key.substring(prefix.length());
                if (!name.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+")) {
                    throw new ConfigException(key + " isn't a valid header name. Use letters, digits and dashes,"
                        + " such as marlin.ops.otlp.headers.x-api-key.");
                }
                config.get(key).filter(v -> !v.isBlank()).ifPresent(v -> headers.put(name, v.strip()));
            }
        }
        Map<String, String> resource = new LinkedHashMap<>();
        resource.put("service.name", config.get("app.name").filter(n -> !n.isBlank()).orElse("unknown_service:java"));
        config.get("app.version").filter(v -> !v.isBlank()).ifPresent(v -> resource.put("service.version", v));
        resource.put("service.instance.id", UUID.randomUUID().toString());
        resource.put("host.name", OpsFeature.host());
        if (!config.profiles().isEmpty()) {
            resource.put("deployment.environment.name", String.join(",", config.profiles()));
        }
        resource.put("process.pid", Long.toString(ProcessHandle.current().pid()));
        resource.put("telemetry.sdk.name", "black-marlin");
        resource.put("telemetry.sdk.language", "java");
        resource.put("telemetry.sdk.version", Marlin.VERSION);
        Clock clock = Clock.systemUTC();
        return Optional.of(new OpsOtlp(app.metrics(), endpoint, interval, headers, resource, clock,
            clock.instant().minus(app.uptime())));
    }

    /** {@code http://collector:4318} becomes {@code http://collector:4318/v1/metrics}; a full path is kept. */
    static URI endpoint(String raw) {
        URI uri;
        try {
            uri = URI.create(raw);
        } catch (IllegalArgumentException e) {
            throw new ConfigException("marlin.ops.otlp.endpoint " + raw + " isn't a URL. Use the collector's OTLP/HTTP address,"
                + " such as http://otel-collector:4318.");
        }
        if (uri.getHost() == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
            throw new ConfigException("marlin.ops.otlp.endpoint " + raw + " needs http:// or https:// and a host, such as"
                + " http://otel-collector:4318. Metrics go over OTLP/HTTP, not gRPC (port 4317).");
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        if (path.endsWith("/v1/metrics")) {
            return uri;
        }
        String base = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        return URI.create(base + "/v1/metrics");
    }

    /** Where the metrics go. */
    URI endpoint() {
        return endpoint;
    }

    @Override
    public void onStart() {
        synchronized (lifecycle) {
            start();
        }
    }

    private void start() {
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("marlin-ops-otlp").factory());
        long every = interval.toMillis();
        timer.scheduleAtFixedRate(this::pushQuietly, every, every, TimeUnit.MILLISECONDS);
        LOG.log(System.Logger.Level.INFO, "Pushing metrics to " + endpoint + " every " + interval.toSeconds() + " s");
    }

    @Override
    public void onStop() {
        synchronized (lifecycle) {
            if (timer == null) {
                return;
            }
            timer.shutdownNow();
            try {
                timer.awaitTermination(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            timer = null;
        }
        pushQuietly();
    }

    private void pushQuietly() {
        try {
            push();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            failed(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * Sends the metrics now.
     *
     * @return the endpoint's status code
     */
    synchronized int push() throws IOException, InterruptedException {
        byte[] body = Json.writeBytes(body(metrics.collect(), resource, startNanos, nanos(clock.instant())));
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint)
            .timeout(TIMEOUT)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status / 100 != 2) {
            String text = response.body() == null ? "" : response.body().strip();
            failed("it answered " + status + (text.isEmpty() ? "" : ": " + (text.length() > 300 ? text.substring(0, 300) + "…" : text))
                + (status == 401 || status == 403 ? ". Check the API key in marlin.ops.otlp.headers." : ""));
        } else if (failing) {
            failing = false;
            LOG.log(System.Logger.Level.INFO, "Pushing metrics to " + endpoint + " works again");
        }
        return status;
    }

    /** Warns once when pushes start failing, not every interval, so a down collector doesn't flood the log. */
    private synchronized void failed(String why) {
        if (failing) {
            return;
        }
        failing = true;
        LOG.log(System.Logger.Level.WARNING, "Couldn't push metrics to " + endpoint + ": " + why
            + ". The app keeps running and tries again every " + interval.toSeconds() + " s; this is logged once until a push works.");
    }

    // ---------------------------------------------------------------- the OTLP JSON body

    /**
     * An {@code ExportMetricsServiceRequest} in OTLP's JSON encoding.
     *
     * @param families   what {@code Metrics.collect()} returned
     * @param resource   the resource attributes, as OTLP key-values
     * @param startNanos when counting started: the app's start
     * @param nowNanos   when the values were read
     */
    static Map<String, Object> body(List<MetricFamily> families, List<Map<String, Object>> resource, long startNanos, long nowNanos) {
        String start = Long.toString(startNanos);
        String now = Long.toString(nowNanos);
        List<Object> out = new ArrayList<>();
        for (MetricFamily f : families) {
            List<Object> points = new ArrayList<>();
            for (MetricFamily.Series s : f.series()) {
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("attributes", attributes(s.tags()));
                if (f.type() != MetricFamily.Type.GAUGE) {
                    point.put("startTimeUnixNano", start);
                }
                point.put("timeUnixNano", now);
                if (f.type() == MetricFamily.Type.TIMER) {
                    Timer.Snapshot t = s.timer();
                    point.put("count", Long.toString(t.count()));
                    point.put("sum", t.sumSeconds());
                    List<String> buckets = new ArrayList<>();
                    for (long b : t.buckets()) {
                        buckets.add(Long.toString(b));
                    }
                    point.put("bucketCounts", buckets);
                    point.put("explicitBounds", bounds());
                } else {
                    if (Double.isNaN(s.value()) || Double.isInfinite(s.value())) {
                        continue;
                    }
                    point.put("asDouble", s.value());
                }
                points.add(point);
            }
            if (points.isEmpty()) {
                continue;
            }
            Map<String, Object> metric = new LinkedHashMap<>();
            metric.put("name", f.name());
            metric.put("description", f.description());
            String unit = unit(f);
            if (!unit.isEmpty()) {
                metric.put("unit", unit);
            }
            switch (f.type()) {
                case COUNTER -> metric.put("sum", Map.of("dataPoints", points, "aggregationTemporality", 2, "isMonotonic", true));
                case GAUGE -> metric.put("gauge", Map.of("dataPoints", points));
                case TIMER -> metric.put("histogram", Map.of("dataPoints", points, "aggregationTemporality", 2));
            }
            out.add(metric);
        }
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("scope", Map.of("name", "dev.blackmarlin", "version", Marlin.VERSION));
        scope.put("metrics", out);
        return Map.of("resourceMetrics", List.of(Map.of(
            "resource", Map.of("attributes", resource),
            "scopeMetrics", List.of(scope))));
    }

    /** UCUM units, as OpenTelemetry expects: {@code s} and {@code By}. */
    private static String unit(MetricFamily f) {
        if (f.type() == MetricFamily.Type.TIMER) {
            return "s";
        }
        return switch (f.unit()) {
            case "seconds" -> "s";
            case "bytes" -> "By";
            case "" -> "";
            default -> f.unit();
        };
    }

    private static List<Double> bounds() {
        List<Double> bounds = new ArrayList<>(Timer.BOUNDS.length);
        for (double b : Timer.BOUNDS) {
            bounds.add(b);
        }
        return bounds;
    }

    static List<Map<String, Object>> attributes(Map<String, String> tags) {
        List<Map<String, Object>> out = new ArrayList<>(tags.size());
        tags.forEach((k, v) -> out.add(Map.of("key", k, "value", Map.of("stringValue", v))));
        return out;
    }

    private static long nanos(Instant at) {
        return at.getEpochSecond() * 1_000_000_000L + at.getNano();
    }
}
