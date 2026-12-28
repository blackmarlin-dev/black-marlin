package dev.blackmarlin.logging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Every line must be one valid JSON object, so it's parsed back here rather than compared as text. */
class JsonRendererTest {

    private static final Instant T = Instant.parse("2026-12-17T10:07:01.877Z");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JsonRenderer renderer = new JsonRenderer(
        new LogSettings(Level.INFO, Map.of(), true, true, false, "com.example", true));

    private static JsonNode parse(String line) {
        assertTrue(line.endsWith("}\n"), line);
        assertEquals(1, line.lines().count(), "one line per entry: " + line);
        return JSON.readTree(line);
    }

    @Test
    void eventsCarryTheStandardFieldsAndKeyValues() {
        JsonNode e = parse(renderer.event(new LogEvent(T, Level.INFO, "com.example.users.UsersService", "Created user 42",
            null, List.of(Map.entry("userId", 42), Map.entry("vip", true), Map.entry("plan", "pro"), Map.entry("level", "x")),
            "3f9a1c2b", "virtual-41")));
        assertEquals("2026-12-17T10:07:01.877Z", e.get("time").asString());
        assertEquals("INFO", e.get("level").asString());
        assertEquals("com.example.users.UsersService", e.get("logger").asString());
        assertEquals("virtual-41", e.get("thread").asString());
        assertEquals("Created user 42", e.get("message").asString());
        assertEquals("3f9a1c2b", e.get("requestId").asString());
        assertEquals(42, e.get("userId").intValue());
        assertTrue(e.get("vip").booleanValue());
        assertEquals("pro", e.get("plan").asString());
        assertEquals("x", e.get("kv.level").asString(), "a key-value can't replace a standard field");
        assertEquals("INFO", e.get("level").asString());
    }

    @Test
    void linesCarryTheTraceAsOpenTelemetryNamesIt() {
        JsonNode e = parse(renderer.event(new LogEvent(T, Level.INFO, "x", "Paid", null,
            List.of(Map.entry("trace_id", "mine")), "3f9a1c2b", null, 0, "4bf92f3577b34da6a3ce929d0e0e4736", "00f067aa0ba902b7")));
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", e.get("trace_id").asString());
        assertEquals("00f067aa0ba902b7", e.get("span_id").asString());
        assertEquals("mine", e.get("kv.trace_id").asString(), "a key-value can't overwrite it");
        JsonNode r = parse(renderer.request(Level.INFO, new dev.blackmarlin.core.log.RequestLog("GET", "/x", 200, 1, null,
            "a", "4bf92f3577b34da6a3ce929d0e0e4736"), T));
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", r.get("trace_id").asString());
    }

    @Test
    void controlCharactersAndNewlinesStayOnOneLine() {
        String message = "line one\nline \"two\"\t\\ end\u0001 ";
        JsonNode e = parse(renderer.event(new LogEvent(T, Level.WARN, "x", message, null, List.of(), null)));
        assertEquals(message, e.get("message").asString());
        assertFalse(e.has("requestId"));
        assertFalse(e.has("thread"));
    }

    @Test
    void errorsKeepTheFullStackTrace() {
        IllegalStateException error = new IllegalStateException("pool exhausted", new java.sql.SQLException("timeout"));
        JsonNode e = parse(renderer.event(new LogEvent(T, Level.ERROR, "x", "Failed", error, List.of(), null)));
        assertEquals("java.lang.IllegalStateException", e.get("error").get("type").asString());
        assertEquals("pool exhausted", e.get("error").get("message").asString());
        String stack = e.get("error").get("stack").asString();
        assertTrue(stack.startsWith("java.lang.IllegalStateException: pool exhausted\n\tat "), stack);
        assertTrue(stack.contains("Caused by: java.sql.SQLException: timeout"), stack);
    }

    @Test
    void requestsAreFieldsACollectorCanFilterOn() {
        JsonNode r = parse(renderer.request(Level.INFO,
            new RequestLog("POST", "/users", 400, 3_104_400, "2 fields are invalid: name, email", "3f9a1c2b"), T));
        assertEquals("dev.blackmarlin.requests", r.get("logger").asString());
        assertEquals("POST /users 400 3.1 ms", r.get("message").asString());
        assertEquals("POST", r.get("method").asString());
        assertEquals("/users", r.get("path").asString());
        assertEquals(400, r.get("status").intValue());
        assertEquals(3.104, r.get("durationMs").doubleValue());
        assertEquals("2 fields are invalid: name, email", r.get("detail").asString());
        assertEquals("DEBUG", parse(renderer.request(Level.DEBUG, new RequestLog("GET", "/health", 200, 1, null, "a"), T))
            .get("level").asString());
    }

    @Test
    void theBannerIsOneEventWithItsRowsAsFields() {
        JsonNode b = parse(renderer.banner(new StartupBanner("0.1.0", "shop-api", 312, List.of(
            StartupBanner.Row.of("listening", "http://localhost:8080"),
            StartupBanner.Row.of("routes", "4 routes", "modules style"))), T));
        assertEquals("Black Marlin 0.1.0 - shop-api ready in 312 ms", b.get("message").asString());
        assertEquals("shop-api", b.get("app").asString());
        assertEquals(312, b.get("readyMs").intValue());
        assertEquals("http://localhost:8080", b.get("listening").asString());
        assertEquals("4 routes, modules style", b.get("routes").asString());
    }

    @Test
    void aValueThatCantBeFormattedStillGivesValidJson() {
        JsonNode line = parse(renderer.unformattable("Charged order", new IllegalStateException("toString broke")));
        assertEquals("Charged order", line.get("message").asString());
        assertTrue(line.get("loggingError").asString().contains("toString broke"));
    }
}
