package dev.blackmarlin.ops;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.spi.Feature;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The ops routes, when {@code marlin.ops.enabled} is true: the ops view at {@code /_marlin/ops},
 * its data at {@code /_marlin/ops/api/snapshot}, and {@code /_marlin/ops/metrics} in Prometheus
 * format. All but the page itself need {@code marlin.ops.token} or the {@code ops:view} permission;
 * profiles and thread dumps need the token or {@code ops:act}.
 *
 * <p>With {@code marlin.ops.otlp.endpoint} set, metrics are also pushed as OTLP/HTTP JSON, whether
 * or not the view is on.
 */
public final class OpsFeature implements Feature {

    @Override
    public String name() {
        return "ops";
    }

    @Override
    public void install(MarlinApp app) {
        OpsOtlp.fromConfig(app).ifPresent(otlp -> app.container().register(OpsOtlp.class, otlp));
        if (!app.config().getBoolean("marlin.ops.enabled", false)) {
            return;
        }
        OpsAccess access = new OpsAccess(app);
        app.beforeListen("ops access", access::checkReachable);
        Metrics metrics = app.metrics();
        OpsSampler sampler = new OpsSampler(app, java.time.Clock.systemUTC());
        app.container().register(OpsSampler.class, sampler);
        app.internalRoute(HttpMethod.GET, "/_marlin/ops", ctx -> {
            ctx.header("Content-Security-Policy", OpsPage.CONTENT_SECURITY_POLICY);
            ctx.header("Cache-Control", "no-store");
            ctx.html(OpsPage.HTML);
        }, "marlin-ops#page");
        OpsProfiler profiler = new OpsProfiler(java.time.Clock.systemUTC(), host());
        app.container().register(OpsProfiler.class, profiler);
        OpsPinned pinned = new OpsPinned();
        if (app.config().getBoolean("marlin.ops.jfr.pinned", true)) {
            app.container().register(OpsPinned.class, pinned);
            metrics.counter("jvm.threads.virtual.pinned", "Virtual threads that blocked while pinned to their carrier for over "
                + OpsPinned.THRESHOLD.toMillis() + " ms", pinned::count);
        }
        OpsThreadDump threads = new OpsThreadDump();

        app.internalRoute(HttpMethod.GET, "/_marlin/ops/api/snapshot", access.guard(OpsAccess.VIEW, ctx -> {
            Map<String, Object> snapshot = new LinkedHashMap<>(sampler.snapshot(ctx.query("history").map("true"::equals).orElse(false)));
            snapshot.put("pinned", pinned.describe());
            snapshot.put("profiling", Map.of("available", Jfr.available(), "recording", profiler.recording()));
            ctx.json(snapshot);
        }), "marlin-ops#snapshot");
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/api/profiles", access.guard(OpsAccess.VIEW, ctx -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("available", Jfr.available());
            out.put("unavailable", Jfr.available() ? null : Jfr.MISSING);
            out.put("maxSeconds", OpsProfiler.MAX_SECONDS);
            out.put("profiles", profiler.list());
            ctx.json(out);
        }), "marlin-ops#profiles");
        app.internalRoute(HttpMethod.POST, "/_marlin/ops/api/profile", access.guard(OpsAccess.ACT, ctx -> {
            int seconds;
            try {
                seconds = Integer.parseInt(ctx.query("seconds").orElse("30").strip());
            } catch (NumberFormatException e) {
                throw HttpStatusException.badRequest("seconds must be a whole number of seconds, 1 to " + OpsProfiler.MAX_SECONDS + ".");
            }
            OpsProfiler.Profile profile = profiler.start(seconds);
            app.audit().record("ops.profile", AuditEvent.Outcome.SUCCESS, null, Map.of("seconds", seconds, "profile", profile.id));
            ctx.status(202).json(profile.describe());
        }), "marlin-ops#profile");
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/api/profile/file", access.guard(OpsAccess.ACT, ctx -> {
            String id = ctx.query("id").orElseThrow(() -> HttpStatusException.badRequest("Name the profile: ?id=..."));
            Path file = profiler.file(id).orElseThrow(() -> new HttpStatusException(404, "There's no finished profile " + id
                + " on this instance. Only the last 3 are kept, and only until the app stops."));
            ctx.download(Download.file(file).contentType("application/octet-stream").filename(file.getFileName().toString()));
        }), "marlin-ops#profile-file");
        app.internalRoute(HttpMethod.POST, "/_marlin/ops/api/thread-dump", access.guard(OpsAccess.ACT, ctx -> {
            Map<String, Object> summary = threads.take();
            app.audit().record("ops.thread-dump", AuditEvent.Outcome.SUCCESS, null, Map.of("threads", summary.get("threads")));
            ctx.json(summary);
        }), "marlin-ops#thread-dump");
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/api/thread-dump/file", access.guard(OpsAccess.ACT, ctx -> {
            byte[] json = threads.last();
            if (json == null) {
                throw new HttpStatusException(404, "No thread dump yet on this instance. Take one with POST /_marlin/ops/api/thread-dump.");
            }
            ctx.download(Download.bytes(json, "application/json").filename("threads-" + host() + "-"
                + threads.lastAt().toString().replace(':', '-') + ".json"));
        }), "marlin-ops#thread-dump-file");
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/metrics", access.guard(OpsAccess.VIEW, ctx -> {
            ctx.bytes(PrometheusText.write(metrics.collect()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                PrometheusText.CONTENT_TYPE);
        }), "marlin-ops#metrics");
    }

    /** Names files after the instance they came from. */
    static String host() {
        String name = System.getenv("HOSTNAME");
        if (name == null || name.isBlank()) {
            try {
                name = java.net.InetAddress.getLocalHost().getHostName();
            } catch (java.io.IOException e) {
                name = "app";
            }
        }
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
