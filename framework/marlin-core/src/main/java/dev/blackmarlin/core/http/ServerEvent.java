package dev.blackmarlin.core.http;

import dev.blackmarlin.core.json.Json;
import java.time.Duration;

/**
 * One server-sent event (ADR 0064): its data, and optionally a name, an id the client sends back
 * as {@code Last-Event-ID} when it reconnects, and how long the client waits before reconnecting.
 *
 * <pre>{@code
 * events.send(ServerEvent.of(order).name("order.paid").id(order.id().toString()));
 * }</pre>
 *
 * @param name  the event's name, which the client listens for; null for the default "message"
 * @param id    the event's id; null for none
 * @param data  a String sent as it is, or any other value sent as JSON
 * @param retry how long the client waits before reconnecting; null to leave it unchanged
 */
public record ServerEvent(String name, String id, Object data, Duration retry) {

    public ServerEvent {
        requireOneLine("name", name);
        requireOneLine("id", id);
        if (retry != null && retry.isNegative()) {
            throw new IllegalArgumentException("A server-sent event's retry can't be negative: " + retry + ".");
        }
    }

    /** An event with only data: a String as it is, anything else as JSON. */
    public static ServerEvent of(Object data) {
        return new ServerEvent(null, null, data, null);
    }

    /** This event with a name, which the client listens for, such as {@code order.paid}. */
    public ServerEvent name(String name) {
        return new ServerEvent(name, id, data, retry);
    }

    /** This event with an id, which the client sends back as {@code Last-Event-ID} when it reconnects. */
    public ServerEvent id(String id) {
        return new ServerEvent(name, id, data, retry);
    }

    /** This event telling the client how long to wait before it reconnects. */
    public ServerEvent retry(Duration retry) {
        return new ServerEvent(name, id, data, retry);
    }

    /** The event as it goes on the wire, ending with the blank line that ends an event. */
    public String wire() {
        StringBuilder s = new StringBuilder();
        if (id != null) {
            s.append("id: ").append(id).append('\n');
        }
        if (name != null) {
            s.append("event: ").append(name).append('\n');
        }
        if (retry != null) {
            s.append("retry: ").append(retry.toMillis()).append('\n');
        }
        String text = data == null ? "" : data instanceof String string ? string : Json.writeOutgoing(data);
        for (String line : text.split("\r\n|\r|\n", -1)) {
            s.append("data: ").append(line).append('\n');
        }
        return s.append('\n').toString();
    }

    private static void requireOneLine(String what, String value) {
        if (value != null && (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0)) {
            throw new IllegalArgumentException("A server-sent event's " + what + " must be one line, but '" + value.strip()
                + "' has a line break. Remove it, or send the text as the event's data.");
        }
    }
}
