package dev.blackmarlin.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The Dev UI's buffer of recent log events. */
class RecentLogsTest {

    private static LogEvent event(Level level, String message, Throwable error, String requestId) {
        return new LogEvent(Instant.now(), level, "com.example.Orders", message, error, List.of(Map.entry("order", 7)), requestId, "main");
    }

    @AfterEach
    void empty() {
        RecentLogs.clear();
    }

    @Test
    void keepsTheLast500NewestFirst() {
        RecentLogs.enable();
        for (int i = 1; i <= 520; i++) {
            RecentLogs.add(event(Level.INFO, "event " + i, null, null));
        }
        List<Map<String, Object>> events = RecentLogs.list(null, null);
        assertEquals(500, events.size());
        assertEquals("event 520", events.getFirst().get("message"));
        assertEquals("event 21", events.getLast().get("message"));
        assertEquals(Map.of("order", "7"), events.getFirst().get("values"));
    }

    @Test
    void filtersByLowestLevelAndRequest() {
        RecentLogs.enable();
        RecentLogs.add(event(Level.DEBUG, "debug", null, "a"));
        RecentLogs.add(event(Level.WARN, "warn", null, "a"));
        RecentLogs.add(event(Level.ERROR, "error", null, "b"));
        assertEquals(List.of("error", "warn"), RecentLogs.list(Level.WARN, null).stream().map(e -> e.get("message")).toList());
        assertEquals(List.of("warn", "debug"), RecentLogs.list(null, "a").stream().map(e -> e.get("message")).toList());
    }

    @Test
    void longStackTracesAreCut() {
        RecentLogs.enable();
        RuntimeException deep = new RuntimeException("x".repeat(20_000));
        RecentLogs.add(event(Level.ERROR, "failed", deep, null));
        String trace = (String) RecentLogs.list(null, null).getFirst().get("error");
        assertTrue(trace.length() < 8_100, String.valueOf(trace.length()));
        assertTrue(trace.endsWith("(cut at 8000 characters)"), trace.substring(trace.length() - 60));
    }
}
