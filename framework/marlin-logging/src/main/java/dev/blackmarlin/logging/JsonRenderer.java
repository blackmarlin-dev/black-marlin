package dev.blackmarlin.logging;

import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * One JSON object per line, for log collectors (Loki, Elasticsearch, CloudWatch, Datadog):
 *
 * <pre>
 * {"time":"2026-12-17T10:07:01.877Z","level":"INFO","logger":"com.acme.users.UsersService","thread":"virtual-41","message":"Created user 42","requestId":"3f9a1c2b","userId":42}
 * {"time":"2026-12-17T10:07:01.878Z","level":"INFO","logger":"dev.blackmarlin.requests","message":"POST /users 201 3.1 ms","method":"POST","path":"/users","status":201,"durationMs":3.104,"requestId":"3f9a1c2b"}
 * </pre>
 *
 * <p>SLF4J key-values become top-level fields; numbers and booleans stay JSON numbers and
 * booleans, anything else is its {@code toString()}. A key that clashes with a standard field is
 * written as {@code kv.<key>}. Exceptions are an {@code error} object with the full stack trace.
 */
final class JsonRenderer implements Renderer {

    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final Set<String> STANDARD = Set.of("time", "level", "logger", "thread", "message", "requestId",
        "trace_id", "span_id", "error");

    private final LogSettings settings;

    JsonRenderer(LogSettings settings) {
        this.settings = settings;
    }

    @Override
    public JsonRenderer with(LogSettings newSettings) {
        return new JsonRenderer(newSettings);
    }

    @Override
    public String event(LogEvent e) {
        Line line = new Line()
            .field("time", TIME.format(e.time()))
            .field("level", e.level().name())
            .field("logger", e.logger());
        if (e.thread() != null) {
            line.field("thread", e.thread());
        }
        line.field("message", e.message());
        if (e.requestId() != null) {
            line.field("requestId", e.requestId());
        }
        if (e.traceId() != null) {
            // OpenTelemetry's log data model names them so, so collectors link the line to the trace.
            line.field("trace_id", e.traceId()).field("span_id", e.spanId());
        }
        for (Map.Entry<String, Object> kv : e.keyValues()) {
            String key = kv.getKey() == null ? "null" : kv.getKey();
            line.field(STANDARD.contains(key) ? "kv." + key : key, kv.getValue());
        }
        if (e.error() != null) {
            line.error(e.error());
        }
        return line.end();
    }

    @Override
    public String request(Level level, RequestLog r, Instant time) {
        String summary = r.method() + " " + r.path() + " " + r.status() + " " + ConsoleRenderer.duration(r.durationNanos());
        Line line = new Line()
            .field("time", TIME.format(time))
            .field("level", level.name())
            .field("logger", "dev.blackmarlin.requests")
            .field("message", summary)
            .field("method", r.method())
            .field("path", r.path())
            .field("status", r.status())
            .field("durationMs", BigDecimal.valueOf(r.durationNanos(), 6).setScale(3, java.math.RoundingMode.HALF_UP))
            .field("requestId", r.requestId());
        if (r.traceId() != null) {
            line.field("trace_id", r.traceId());
        }
        if (r.detail() != null) {
            line.field("detail", r.detail());
        }
        return line.end();
    }

    @Override
    public String banner(StartupBanner b, Instant time) {
        String message = "Black Marlin " + b.version() + (b.app() == null ? "" : " - " + b.app()) + " ready in "
            + b.readyMillis() + " ms";
        Line line = new Line()
            .field("time", TIME.format(time))
            .field("level", Level.INFO.name())
            .field("logger", "dev.blackmarlin")
            .field("message", message)
            .field("version", b.version());
        if (b.app() != null) {
            line.field("app", b.app());
        }
        line.field("readyMs", b.readyMillis());
        for (StartupBanner.Row row : b.rows()) {
            String key = STANDARD.contains(row.label()) ? "kv." + row.label() : row.label();
            line.field(key, String.join(", ", row.parts()));
        }
        return line.end();
    }

    @Override
    public String unformattable(String fallback, RuntimeException error) {
        return new Line()
            .field("time", TIME.format(Instant.now()))
            .field("level", Level.WARN.name())
            .field("logger", "dev.blackmarlin.logging")
            .field("message", fallback)
            .field("loggingError", "marlin-logging couldn't format this line: " + error)
            .end();
    }

    /** Builds one JSON object, written on a single line. */
    private final class Line {

        private final StringBuilder out = new StringBuilder(256).append('{');
        private boolean first = true;

        Line field(String key, Object value) {
            if (!first) {
                out.append(',');
            }
            first = false;
            string(key);
            out.append(':');
            value(value);
            return this;
        }

        void error(Throwable t) {
            if (!first) {
                out.append(',');
            }
            first = false;
            string("error");
            out.append(":{");
            string("type");
            out.append(':');
            string(t.getClass().getName());
            if (t.getMessage() != null) {
                out.append(',');
                string("message");
                out.append(':');
                string(t.getMessage());
            }
            out.append(',');
            string("stack");
            out.append(':');
            StringWriter trace = new StringWriter();
            t.printStackTrace(new PrintWriter(trace));
            string(trace.toString().stripTrailing());
            out.append('}');
        }

        String end() {
            return out.append("}\n").toString();
        }

        private void value(Object value) {
            switch (value) {
                case null -> out.append("null");
                case Boolean b -> out.append(b);
                case Integer _, Long _, Short _, Byte _, BigInteger _ -> out.append(value);
                case BigDecimal d -> out.append(d.toPlainString());
                case Double d when Double.isFinite(d) -> out.append(d);
                case Float f when Float.isFinite(f) -> out.append(f);
                default -> string(String.valueOf(value));
            }
        }

        /** A JSON string: quotes, backslashes and control characters escaped (RFC 8259). */
        private void string(String s) {
            out.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        // U+2028 and U+2029 are valid JSON but break JavaScript-based line readers.
                        if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                            out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            out.append(c);
                        }
                    }
                }
            }
            out.append('"');
        }
    }
}
