package dev.blackmarlin.dev;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigKey;
import dev.blackmarlin.core.config.ConfigRecords;
import dev.blackmarlin.core.config.ConfigReloader;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.Route;
import dev.blackmarlin.core.spi.Feature;
import java.util.ArrayList;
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

    /** The header the Dev UI sends with actions, so a cross-site form can't trigger them. */
    private static final String DEV_HEADER = "X-Marlin-Dev";

    @Override
    public String name() {
        return "dev-ui";
    }

    @Override
    public void install(MarlinApp app) {
        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        // Routes are complete once the app listens, so the page is made on the first request.
        java.util.concurrent.atomic.AtomicReference<String> page = new java.util.concurrent.atomic.AtomicReference<>();
        app.internalRoute(HttpMethod.GET, "/_marlin", ctx -> ctx.html(page.updateAndGet(html -> html != null ? html
            : DevUiPage.html(app.routes().stream()
                .filter(r -> r.internal() && r.path().startsWith("/_marlin/api/"))
                .map(r -> r.method() + " " + r.path())
                .toList()))), "marlin-dev#ui");
        // The Dev UI polls its API; those requests are logged at DEBUG, not between the app's own.
        app.use("/_marlin/api", (ctx, next) -> {
            ctx.attribute(dev.blackmarlin.core.http.Context.QUIET, true);
            next.run();
        });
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
        ClassLoader loader = Thread.currentThread().getContextClassLoader() != null
            ? Thread.currentThread().getContextClassLoader() : DevModeFeature.class.getClassLoader();
        Map<String, Object> routeErrors = DevOverview.routeErrors(loader);
        Map<String, String> routeAccess = DevOverview.routeAccess(loader);
        app.internalRoute(HttpMethod.GET, "/_marlin/api/routes", ctx -> {
            List<Map<String, Object>> routes = app.routes().stream().map(route -> {
                Map<String, Object> described = describe(route);
                described.put("errors", routeErrors.getOrDefault(route.source(), List.of()));
                described.put("access", routeAccess.get(route.source()));
                return described;
            }).toList();
            ctx.json(routes);
        }, "marlin-dev#routes");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/config", ctx -> {
            Map<String, Object> out = new LinkedHashMap<>();
            app.config().describe().forEach((key, value) -> out.put(key, Map.of(
                "value", value, "source", app.config().source(key).orElse("unknown"))));
            ctx.json(out);
        }, "marlin-dev#config");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/config/records", ctx -> {
            ConfigReloader reloader = app.container().get(ConfigReloader.class);
            Config current = reloader.current();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("version", reloader.version());
            out.put("restartRequired", reloader.restartRequired());
            out.put("last", reloader.history().stream().findFirst().map(DevModeFeature::change).orElse(null));
            out.put("records", app.container().find(ConfigRecords.class)
                .map(records -> records.all().stream().map(b -> record(current, b)).toList()).orElse(List.of()));
            ctx.json(out);
        }, "marlin-dev#config-records");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/config/reload", ctx -> {
            if (ctx.header(DEV_HEADER).isEmpty()) {
                throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to reload config; the Dev UI does.");
            }
            ctx.json(change(app.container().get(ConfigReloader.class).reload()));
        }, "marlin-dev#config-reload");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/overview", ctx -> ctx.json(DevOverview.overview(app)),
            "marlin-dev#overview");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/health", ctx -> ctx.json(app.health()), "marlin-dev#health");
        List<Map<String, Object>> modules = DevOverview.modules(loader);
        app.internalRoute(HttpMethod.GET, "/_marlin/api/modules", ctx -> ctx.json(modules), "marlin-dev#modules");
    }

    private static Map<String, Object> change(ConfigReloader.Change c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", c.version());
        out.put("at", c.at().toString());
        out.put("applied", c.applied());
        out.put("changed", c.changed());
        out.put("live", c.live());
        out.put("restartRequired", c.restartRequired());
        out.put("error", c.error());
        out.put("trigger", c.trigger());
        return out;
    }

    /** A @Config record's keys with their values, masked when they look secret, and where each came from. */
    private static Map<String, Object> record(Config config, ConfigRecords.Bound<?> bound) {
        List<Map<String, Object>> keys = new ArrayList<>();
        for (ConfigKey key : bound.reader().keys()) {
            String value = switch (key.shape()) {
                case VALUE -> config.lookup(key.key()).orElse(key.defaultValue());
                case LIST -> {
                    List<String> items = config.getList(key.key());
                    yield items.isEmpty() ? config.lookup(key.key()).orElse(null) : String.join(", ", items);
                }
                case MAP -> {
                    List<String> entries = config.keys().stream().filter(key::covers)
                        .map(k -> k.substring(key.key().length() + 1) + "=" + config.get(k).orElse("")).toList();
                    yield entries.isEmpty() ? null : String.join(", ", entries);
                }
            };
            String source = config.lookupSource(key.key())
                .or(() -> config.keys().stream().filter(key::covers).findFirst().flatMap(config::source))
                .orElse(value != null && key.defaultValue() != null ? "@Default" : "not set");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key.key());
            row.put("type", key.type());
            row.put("value", value == null ? null : key.secret() || config.isSecret(key.key()) ? "******" : value);
            row.put("source", source);
            row.put("description", key.description());
            row.put("live", key.live());
            keys.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("record", bound.reader().type().getSimpleName());
        out.put("prefix", bound.reader().prefix());
        out.put("module", bound.reader().module());
        out.put("keys", keys);
        return out;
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
