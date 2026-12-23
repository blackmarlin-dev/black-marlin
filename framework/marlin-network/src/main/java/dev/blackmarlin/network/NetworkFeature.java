package dev.blackmarlin.network;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.client.DeviceContext;
import dev.blackmarlin.core.client.NetworkContext;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Connects the app's {@link Networks} as it starts (ADR 0059): to {@link NetworkContext}, to any
 * provided {@link NetworkIntelligence}, and around every route, to record sightings. The Tor exit
 * list is downloaded once the app listens and stops with it.
 */
public final class NetworkFeature implements Feature {

    @Override
    public String name() {
        return "network";
    }

    @Override
    public void install(MarlinApp app) {
        List<Networks> found = provided(app, Networks.class);
        if (found.isEmpty()) {
            return;
        }
        if (found.size() > 1) {
            throw new IllegalStateException("An app keeps one record of networks, but " + found.size() + " Networks are provided."
                + " Keep one provider.");
        }
        Networks networks = found.getFirst();
        NetworkContext context = app.container().get(NetworkContext.class);
        networks.connect(app.container().get(DeviceContext.class), context);
        context.connect(networks::resolve);
        provided(app, NetworkIntelligence.class).stream().findFirst().ifPresent(networks::intelligenceIfUnset);
        app.useInterceptor(invocation -> {
            try {
                return invocation.proceed();
            } finally {
                networks.afterRequest(invocation.context());
            }
        });
        if (app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            // The Dev UI's Networks section; never outside dev.
            app.internalRoute(HttpMethod.GET, "/_marlin/api/network", ctx -> ctx.json(networks.devStatus(50)), "marlin-network#dev-ui");
        }
        TorExits tor = networks.tor();
        if (tor != null) {
            app.afterListen("tor-exits", running -> tor.start());
            app.onShutdown("tor-exits", tor::stop);
        }
    }

    private static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }
}
