package dev.blackmarlin.sockets;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/** The app's {@link Socket} classes. Generated wiring adds them, one call per class. */
public final class SocketEndpoints {

    private final List<SocketEndpoint> endpoints = new ArrayList<>();

    private SocketEndpoints() {
    }

    /** The app's sockets, created on first use. */
    public static SocketEndpoints of(Container container) {
        synchronized (container) {
            return container.find(SocketEndpoints.class).orElseGet(() -> {
                SocketEndpoints endpoints = new SocketEndpoints();
                container.register(SocketEndpoints.class, endpoints);
                return endpoints;
            });
        }
    }

    public synchronized void add(SocketEndpoint endpoint) {
        for (SocketEndpoint existing : endpoints) {
            if (existing.path().equals(endpoint.path())) {
                throw new IllegalStateException(endpoint.source() + " and " + existing.source() + " both serve sockets at "
                    + endpoint.path() + ". Give one another path in @Socket.");
            }
        }
        endpoints.add(endpoint);
    }

    public synchronized List<SocketEndpoint> list() {
        return List.copyOf(endpoints);
    }
}
