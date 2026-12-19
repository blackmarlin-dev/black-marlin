package dev.blackmarlin.ops;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.spi.Feature;

/**
 * The ops routes, when {@code marlin.ops.enabled} is true: {@code /_marlin/ops/metrics} in
 * Prometheus format, reachable with {@code marlin.ops.token} or the {@code ops:view} permission.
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
        app.internalRoute(HttpMethod.GET, "/_marlin/ops/metrics", access.guard(OpsAccess.VIEW, ctx -> {
            ctx.bytes(PrometheusText.write(metrics.collect()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                PrometheusText.CONTENT_TYPE);
        }), "marlin-ops#metrics");
    }
}
