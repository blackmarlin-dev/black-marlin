package dev.blackmarlin.logging;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The last log events, for the Dev UI's Logs section. Kept only when the Dev UI is on; in
 * production nothing is stored.
 */
final class RecentLogs {

    static final int KEEP = 500;
    private static final int MAX_TRACE = 8_000;

    private static volatile boolean on;
    private static long next;
    private static final Deque<Map<String, Object>> EVENTS = new ArrayDeque<>();

    private RecentLogs() {
    }

    static void enable() {
        on = true;
    }

    static void add(LogEvent e) {
        if (!on) {
            return;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 0L);
        row.put("at", e.time().toString());
        row.put("level", e.level().name());
        row.put("logger", e.logger());
        row.put("message", e.message());
        row.put("error", e.error() == null ? null : trace(e.error()));
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> kv : e.keyValues()) {
            values.put(kv.getKey(), String.valueOf(kv.getValue()));
        }
        row.put("values", values);
        row.put("requestId", e.requestId());
        row.put("thread", e.thread());
        synchronized (EVENTS) {
            row.put("id", ++next);
            EVENTS.addLast(row);
            while (EVENTS.size() > KEEP) {
                EVENTS.removeFirst();
            }
        }
    }

    /**
     * Newest first.
     *
     * @param least     the lowest level to include, or null for all
     * @param requestId only this request's events, or null
     */
    static List<Map<String, Object>> list(Level least, String requestId) {
        List<Map<String, Object>> out = new ArrayList<>();
        synchronized (EVENTS) {
            var it = EVENTS.descendingIterator();
            while (it.hasNext()) {
                Map<String, Object> row = it.next();
                if (least != null && Level.valueOf((String) row.get("level")).ordinal() < least.ordinal()) {
                    continue;
                }
                if (requestId != null && !requestId.equals(row.get("requestId"))) {
                    continue;
                }
                out.add(row);
            }
        }
        return out;
    }

    static void clear() {
        synchronized (EVENTS) {
            EVENTS.clear();
        }
    }

    private static String trace(Throwable error) {
        StringWriter out = new StringWriter();
        error.printStackTrace(new PrintWriter(out));
        String text = out.toString();
        return text.length() <= MAX_TRACE ? text : text.substring(0, MAX_TRACE) + "\n… (cut at " + MAX_TRACE + " characters)";
    }
}
