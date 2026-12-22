package dev.blackmarlin.mongo;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Feature;
import java.time.Duration;
import java.util.List;

/**
 * Starts the app's {@link OnChange} listeners before it takes requests, and stops them on shutdown.
 * {@code marlin.mongo.changes.enabled: false} runs none on this instance; another instance with them
 * on takes their leases.
 */
public final class MongoChangeFeature implements Feature {

    @Override
    public String name() {
        return "mongo-changes";
    }

    @Override
    public void install(MarlinApp app) {
        List<ChangeStreams.Definition<?>> listeners = app.container().find(ChangeStreams.class)
            .map(ChangeStreams::list).orElse(List.of());
        if (listeners.isEmpty()) {
            return;
        }
        Mongo mongo = app.container().find(Mongo.class).orElseThrow(() -> new IllegalStateException(listeners.getFirst().name()
            + " is an @OnChange listener, but no module provides Mongo. Import MongoModule (marlin add mongo writes it)."));
        Config config = app.config();
        if (!config.getBoolean("marlin.mongo.changes.enabled", true)) {
            return;
        }
        Duration lease = config.getDuration("marlin.mongo.changes.lease", Duration.ofSeconds(30));
        ChangeStreamRunner runner = new ChangeStreamRunner(mongo, listeners, lease);
        // Before requests, so a listener's first run sees every write the app makes.
        app.beforeListen("MongoDB change listeners", runner::start);
        app.onShutdown("MongoDB change listeners", runner::close);
    }
}
