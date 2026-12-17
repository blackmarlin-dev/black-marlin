package dev.blackmarlin.logging;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.Feature;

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
    }
}
