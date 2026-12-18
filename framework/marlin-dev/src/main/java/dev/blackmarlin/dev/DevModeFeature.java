package dev.blackmarlin.dev;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.Route;
import dev.blackmarlin.core.spi.Feature;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Dev UI at {@code /_marlin}: the SQL recent requests ran, routes, effective config with
 * sources, and health. Active in
 * the {@code dev} profile, or when {@code marlin.dev.enabled: true}. Never add this module to a
 * production build; {@code marlin build} leaves it out.
 */
public final class DevModeFeature implements Feature {

    @Override
    public String name() {
        return "dev-ui";
    }

    @Override
    public void install(MarlinApp app) {
        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin", ctx -> ctx.html(DevUiPage.HTML), "marlin-dev#ui");
        app.startupLink("dev ui", "/_marlin");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/info", ctx -> {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("version", Marlin.VERSION);
            info.put("profiles", app.config().profiles());
            info.put("java", Runtime.version().toString());
            info.put("uptimeSeconds", app.uptime().toSeconds());
            info.put("globalPrefix", app.globalPrefix());
            ctx.json(info);
        }, "marlin-dev#info");
        RecentRequests recent = new RecentRequests();
        app.onRequestCompleted(recent::add);
        app.internalRoute(HttpMethod.GET, "/_marlin/api/queries", ctx -> ctx.json(Map.of(
            "keep", RecentRequests.KEEP, "requests", recent.list())), "marlin-dev#queries");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/routes", ctx -> {
            List<Map<String, Object>> routes = app.routes().stream().map(DevModeFeature::describe).toList();
            ctx.json(routes);
        }, "marlin-dev#routes");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/config", ctx -> {
            Map<String, Object> out = new LinkedHashMap<>();
            app.config().describe().forEach((key, value) -> out.put(key, Map.of(
                "value", value, "source", app.config().source(key).orElse("unknown"))));
            ctx.json(out);
        }, "marlin-dev#config");
    }

    private static Map<String, Object> describe(Route route) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("method", route.method().name());
        out.put("path", route.path());
        out.put("source", route.source());
        out.put("internal", route.internal());
        out.put("middleware", route.middlewares().size());
        return out;
    }
}
