package dev.blackmarlin.logging;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.Feature;
import java.util.Map;

/**
 * Applies the app's {@code marlin.log.*} config when it starts. Until then, logging follows
 * system properties and environment variables only.
 */
public final class LoggingFeature implements Feature {

    /** Called by Black Marlin through {@link java.util.ServiceLoader}. */
    public LoggingFeature() {
    }

    @Override
    public String name() {
        return "logging";
    }

    @Override
    public void install(MarlinApp app) {
        Logging.configure(LogSettings.fromConfig(app.config(), app.basePackage()));
        Logging.bridgeJul();
        if (app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            devRoutes(app);
        }
    }

    /** The Dev UI's Logs section: the last 500 events, newest first, by level or request. */
    private static void devRoutes(MarlinApp app) {
        RecentLogs.enable();
        app.internalRoute(HttpMethod.GET, "/_marlin/api/logs", ctx -> {
            Level least;
            try {
                least = ctx.query("level").filter(v -> !v.isBlank()).map(v -> Level.parse("level", v)).orElse(null);
            } catch (ConfigException e) {
                throw HttpStatusException.badRequest(e.getMessage());
            }
            String request = ctx.query("request").filter(v -> !v.isBlank()).orElse(null);
            ctx.json(Map.of("keep", RecentLogs.KEEP, "events", RecentLogs.list(least, request)));
        }, "marlin-logging#logs");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/logs/clear", ctx -> {
            if (ctx.header("X-Marlin-Dev").isEmpty()) {
                throw new HttpStatusException(403, "Send the X-Marlin-Dev header to clear the logs; the Dev UI does.");
            }
            RecentLogs.clear();
            ctx.noContent();
        }, "marlin-logging#logs-clear");
    }
}
