package dev.blackmarlin.core.http;

import dev.blackmarlin.core.spi.Broadcast;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sends server-sent events to every stream subscribed to a channel, on every instance of the app
 * (ADR 0064). Inject it anywhere; streams join channels with {@link EventStream#subscribe}.
 *
 * <pre>{@code
 * channels.publish("orders:" + tenant, ServerEvent.of(order).name("order.paid"));
 * }</pre>
 *
 * <p>Events travel between instances on the app's {@link Broadcast}: within this process by
 * default, or through Redis with marlin-redis. Delivery is best effort. When the broadcast reports
 * a gap, the streams it could have missed events for are closed, so their clients reconnect and
 * reload what they show.
 */
public final class EventChannels implements Broadcast.Subscriber {

    static final String BROADCAST_CHANNEL = "marlin.events";

    private final Set<DefaultEventStream> open = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Set<DefaultEventStream>> subscribers = new ConcurrentHashMap<>();
    private volatile Broadcast broadcast;
    private volatile boolean stopping;

    /**
     * Sends {@code event} to every stream subscribed to {@code channel}, on every instance.
     *
     * @param channel a name such as {@code orders} or {@code orders:acme}
     * @param event   the event
     */
    public void publish(String channel, ServerEvent event) {
        String wire = event.wire();
        Broadcast to = broadcast;
        if (to == null) {
            deliver(channel, wire);
        } else {
            to.publish(BROADCAST_CHANNEL, channel + "\n" + wire);
        }
    }

    /** Sends data to every stream subscribed to {@code channel}: a String as it is, anything else as JSON. */
    public void publish(String channel, Object data) {
        publish(channel, data instanceof ServerEvent event ? event : ServerEvent.of(data));
    }

    /** Sends a named event to every stream subscribed to {@code channel}. */
    public void publish(String channel, String name, Object data) {
        publish(channel, ServerEvent.of(data).name(name));
    }

    /** The streams open on this instance. */
    public int open() {
        return open.size();
    }

    /** The streams on this instance subscribed to {@code channel}. */
    public int subscribers(String channel) {
        Set<DefaultEventStream> streams = subscribers.get(channel);
        return streams == null ? 0 : streams.size();
    }

    @Override
    public void connect(Broadcast broadcast) {
        broadcast.subscribe(BROADCAST_CHANNEL, new Broadcast.Listener() {
            @Override
            public void onMessage(String message) {
                int newline = message.indexOf('\n');
                if (newline > 0) {
                    deliver(message.substring(0, newline), message.substring(newline + 1));
                }
            }

            @Override
            public void onGap() {
                subscribers.values().forEach(streams -> streams.forEach(DefaultEventStream::close));
            }
        });
        this.broadcast = broadcast;
    }

    /** Closes every open stream, as shutdown starts; new streams are refused from then on. */
    public void closeAll() {
        stopping = true;
        open.forEach(DefaultEventStream::close);
    }

    boolean stopping() {
        return stopping;
    }

    private void deliver(String channel, String wire) {
        Set<DefaultEventStream> streams = subscribers.get(channel);
        if (streams != null) {
            streams.forEach(stream -> stream.enqueue(wire));
        }
    }

    void opened(DefaultEventStream stream) {
        open.add(stream);
        if (stopping) {
            stream.close();
        }
    }

    void closed(DefaultEventStream stream) {
        open.remove(stream);
    }

    void subscribe(String channel, DefaultEventStream stream) {
        subscribers.computeIfAbsent(channel, k -> ConcurrentHashMap.newKeySet()).add(stream);
    }

    void unsubscribe(String channel, DefaultEventStream stream) {
        subscribers.computeIfPresent(channel, (k, streams) -> {
            streams.remove(stream);
            return streams.isEmpty() ? null : streams;
        });
    }
}
