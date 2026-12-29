package dev.blackmarlin.sockets;

import dev.blackmarlin.core.json.Json;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The last messages in and out, for the Dev UI's sockets section. On only in development
 * ({@code marlin.dev.enabled}); elsewhere it keeps nothing.
 */
final class SocketLog {

    static final int KEPT = 100;
    private static final int SHOWN = 300;

    /** One message: when, which way ({@code in} or {@code out}), on which connection, its type and the start of it. */
    record Entry(Instant at, String direction, String path, String connection, String type, int size, String text) {
    }

    private final boolean on;
    private final Deque<Entry> entries = new ArrayDeque<>();

    SocketLog(boolean on) {
        this.on = on;
    }

    boolean on() {
        return on;
    }

    void text(Connection connection, String direction, String text) {
        if (!on) {
            return;
        }
        String type = null;
        if (text.length() <= 64 * 1024 && text.startsWith("{")) {
            try {
                if (Json.parse(text) instanceof Map<?, ?> m && m.get("type") instanceof String t) {
                    type = t;
                }
            } catch (RuntimeException e) {
                // Not an envelope: shown as text.
            }
        }
        add(new Entry(Instant.now(), direction, connection.path(), connection.id(), type, text.length(),
            text.length() > SHOWN ? text.substring(0, SHOWN) + "..." : text));
    }

    void binary(Connection connection, String direction, int size) {
        if (on) {
            add(new Entry(Instant.now(), direction, connection.path(), connection.id(), null, size, null));
        }
    }

    private synchronized void add(Entry entry) {
        entries.addFirst(entry);
        while (entries.size() > KEPT) {
            entries.removeLast();
        }
    }

    /** Newest first. */
    synchronized List<Map<String, Object>> recent() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Entry e : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", e.at().toString());
            m.put("direction", e.direction());
            m.put("path", e.path());
            m.put("connection", e.connection());
            m.put("type", e.type());
            m.put("size", e.size());
            m.put("text", e.text());
            out.add(m);
        }
        return out;
    }
}
