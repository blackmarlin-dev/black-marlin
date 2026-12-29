package dev.blackmarlin.events;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;

/**
 * The Dev UI's App events section (ADR 0089, phase 2): with the Dev UI on
 * ({@code marlin.dev.enabled}, on in the dev profile), {@link AppEvents} keeps the last 50 emits
 * and listener failures, and {@code /_marlin/api/app-events} serves them with each event type's
 * listeners. Otherwise nothing is kept and the route isn't there.
 */
public final class EventsFeature implements Feature {

    /** How many emits and failures the Dev UI shows. */
    static final int KEPT = 50;

    @Override
    public String name() {
        return "events";
    }

    @Override
    public void install(MarlinApp app) {
        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        AppEvents events = AppEvents.of(app.container());
        events.keepRecent(KEPT);
        app.internalRoute(HttpMethod.GET, "/_marlin/api/app-events", ctx -> ctx.json(events.describe()),
            "marlin-events#app-events");
    }
}
