package dev.blackmarlin.core.http;

import java.util.Optional;

/**
 * A server-sent events stream to one client (ADR 0064). A route gets one by taking it as a
 * parameter; the response is {@code text/event-stream} and stays open until the client goes away,
 * the stream is closed, or the app shuts down.
 *
 * <p>Send from the route, looping while the stream is open:
 *
 * <pre>{@code
 * @Get("/ticks")
 * public void ticks(EventStream events) throws InterruptedException {
 *     while (events.isOpen()) {
 *         events.send("tick", Instant.now());
 *         Thread.sleep(1000);
 *     }
 * }
 * }</pre>
 *
 * <p>Or subscribe it to channels and return; {@link EventChannels#publish} then reaches it from any
 * instance:
 *
 * <pre>{@code
 * @Get("/orders/live")
 * public void live(EventStream events, @CurrentUser User user) {
 *     events.subscribe("orders:" + user.tenant());
 * }
 * }</pre>
 *
 * <p>Sending is safe from any thread. A comment goes out every {@code marlin.server.events.heartbeat}
 * (15s), so proxies keep the connection and a client that went away is noticed.
 */
public interface EventStream {

    /** Sends an event with only data: a String as it is, anything else as JSON. */
    default void send(Object data) {
        send(ServerEvent.of(data));
    }

    /** Sends a named event, which the client listens for, such as {@code order.paid}. */
    default void send(String name, Object data) {
        send(ServerEvent.of(data).name(name));
    }

    /** Sends an event. Does nothing once the stream is closed. */
    void send(ServerEvent event);

    /** Sends a comment, which clients ignore. */
    void comment(String text);

    /**
     * Delivers what {@link EventChannels#publish} sends to {@code channel}, until the stream closes.
     *
     * @param channel a name such as {@code orders} or {@code orders:acme}
     * @return this stream
     */
    EventStream subscribe(String channel);

    /** Stops delivering {@code channel}'s events. */
    EventStream unsubscribe(String channel);

    /** The {@code Last-Event-ID} the client sent when it reconnected, to resume after that event. */
    Optional<String> lastEventId();

    /** Whether the stream is still open: false once the client went away, it was closed, or the app is stopping. */
    boolean isOpen();

    /** Runs {@code task} once the stream closes, for whatever reason. */
    EventStream onClose(Runnable task);

    /** Ends the response. The client's EventSource reconnects unless told otherwise. */
    void close();

    /** The work a route does with its stream; it may block, loop or return at once. */
    @FunctionalInterface
    interface Handler {
        void accept(EventStream events) throws Exception;
    }
}
