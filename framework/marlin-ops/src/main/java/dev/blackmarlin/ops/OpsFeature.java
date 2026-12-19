package dev.blackmarlin.ops;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.spi.Feature;

/**
 * The ops routes, when {@code marlin.ops.enabled} is true: the ops view at {@code /_marlin/ops},
 * its data at {@code /_marlin/ops/api/snapshot}, and {@code /_marlin/ops/metrics} in Prometheus
 * format. All but the page itself need {@code marlin.ops.token} or the {@code ops:view} permission.
 */
public final class OpsFeature implements Feature {

    @Override
    public String name() {
        return "ops";
    }

    @Override
    public void install(MarlinApp app) {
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
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/api/snapshot", access.guard(OpsAccess.VIEW,
            ctx -> ctx.json(sampler.snapshot(ctx.query("history").map("true"::equals).orElse(false)))), "marlin-ops#snapshot");
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/metrics", access.guard(OpsAccess.VIEW, ctx -> {
            ctx.bytes(PrometheusText.write(metrics.collect()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                PrometheusText.CONTENT_TYPE);
        }), "marlin-ops#metrics");
    }
}
