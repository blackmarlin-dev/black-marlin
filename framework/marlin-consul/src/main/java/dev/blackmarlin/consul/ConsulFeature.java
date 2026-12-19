package dev.blackmarlin.consul;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.Feature;
import java.util.Optional;

/**
 * Registers the app in Consul when {@code marlin.consul.url} is set: once the server listens, and
 * removed as shutdown starts. Off in the test profile unless {@code marlin.consul.register} is
 * true; set it to false for an app that only looks services up.
 */
public final class ConsulFeature implements Feature {

    @Override
    public String name() {
        return "consul";
    }

    @Override
    public void install(MarlinApp app) {
        Optional<Consul> consul = Consul.fromConfig(app.config());
        if (consul.isEmpty() || !app.config().getBoolean("marlin.consul.register", !app.config().hasProfile("test"))) {
            return;
        }
        ConsulRegistration registration = new ConsulRegistration(consul.get(), app.config());
        app.afterListen("consul", running -> registration.register(running.port()));
        app.onShutdown("consul", registration::deregister);
    }
}
