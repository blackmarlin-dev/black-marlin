package dev.blackmarlin.core.spi;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Short messages to every instance of the app, such as "forget the cached roles of ada". Without
 * a provider, MarlinApp uses {@link #local()}, which reaches this instance only; marlin-redis
 * provides one that reaches all of them. Delivery is best effort: a listener told of a gap
 * ({@link Listener#onGap()}) must assume it missed messages.
 */
public interface Broadcast {

    /** Sends {@code message} to every listener of {@code channel}, on every instance, this one included. */
    void publish(String channel, String message);

    /** Listens on {@code channel}. Listeners run on a background thread and must return quickly. */
    void subscribe(String channel, Listener listener);

    /** Receives a channel's messages. */
    interface Listener {

        void onMessage(String message);

        /**
         * Messages may have been missed, for example while the connection to Redis was down.
         * Throw away whatever a missed message could have made stale.
         */
        default void onGap() {
        }
    }

    /**
     * A provider with state that other instances' changes make stale, such as a cache. MarlinApp
     * connects every one to the app's {@link Broadcast} when it starts.
     */
    interface Subscriber {
        void connect(Broadcast broadcast);
    }

    /** Messages within this process only: right for a single instance and for tests. */
    static Broadcast local() {
        return new Broadcast() {
            private final Map<String, List<Listener>> listeners = new ConcurrentHashMap<>();

            @Override
            public void publish(String channel, String message) {
                listeners.getOrDefault(channel, List.of()).forEach(l -> l.onMessage(message));
            }

            @Override
            public void subscribe(String channel, Listener listener) {
                listeners.computeIfAbsent(channel, c -> new CopyOnWriteArrayList<>()).add(listener);
            }
        };
    }
}
