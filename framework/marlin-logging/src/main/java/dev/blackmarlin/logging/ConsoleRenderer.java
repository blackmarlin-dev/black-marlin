package dev.blackmarlin.logging;

import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns log events into console text. Every line starts with the time and a label column (the
 * level, or the method for a request), then a name column (the logger, or the path), then the
 * message:
 *
 * <pre>
 * 11:07:01.204  GET     /users/42               200    3.1 ms
 * 11:07:01.877  INFO    users.UsersService      Created user 42
 * </pre>
 *
 * <p>Not thread-safe: the name column widens as longer names appear, so callers render under a
 * lock.
 */
final class ConsoleRenderer implements Renderer {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT);
    private static final int LABEL_WIDTH = 7;
    private static final int MIN_NAME_WIDTH = 24;
    private static final int MAX_NAME_WIDTH = 36;
    /** Lines that continue an entry start under the label column. */
    private static final String INDENT = " ".repeat(14);
    private static final int FRAMES_WITHOUT_YOURS = 6;
    private static final List<String> LIBRARY_PACKAGES = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.",
        "dev.blackmarlin.", "org.slf4j.", "org.junit.", "org.gradle.", "worker.org.gradle.", "tools.jackson.",
        "com.fasterxml.", "org.snakeyaml.", "kotlin.", "scala.");

    private static final String BOLD = "1";
    private static final String DIM = "2";
    private static final String RED = "31";
    private static final String GREEN = "32";
    private static final String YELLOW = "33";
    private static final String BLUE = "34";
    private static final String CYAN = "36";

    private final LogSettings settings;
    private final ZoneId zone;
    private int nameWidth;

    ConsoleRenderer(LogSettings settings, ZoneId zone) {
        this(settings, zone, MIN_NAME_WIDTH);
    }

    private ConsoleRenderer(LogSettings settings, ZoneId zone, int nameWidth) {
        this.settings = settings;
        this.zone = zone;
        this.nameWidth = nameWidth;
    }

    /** A renderer with new settings that keeps the current column width. */
    @Override
    public ConsoleRenderer with(LogSettings newSettings) {
        return new ConsoleRenderer(newSettings, zone, nameWidth);
    }

    @Override
    public String request(Level level, RequestLog r, Instant time) {
        return request(r, time);
    }

    @Override
    public String banner(StartupBanner b, Instant time) {
        return banner(b);
    }

    @Override
    public String unformattable(String fallback, RuntimeException error) {
        return fallback + "  [marlin-logging couldn't format this line: " + error + "]\n";
    }

    // ------------------------------------------------------------------ log lines

    @Override
    public String event(LogEvent e) {
        StringBuilder out = new StringBuilder();
        out.append(paint(TIME.format(e.time().atZone(zone)), DIM)).append("  ")
            .append(paint(pad(e.level().name(), LABEL_WIDTH), levelStyle(e.level()))).append(' ')
            .append(paint(column(shortName(e.logger())), DIM)).append("  ")
            .append(indentLines(e.message()));
        String separator = "  ";
        for (Map.Entry<String, Object> kv : e.keyValues().subList(e.inMessage(), e.keyValues().size())) {
            out.append(separator).append(paint(kv.getKey() + "=" + kv.getValue(), DIM));
            separator = " ";
        }
        if (e.requestId() != null && e.level().ordinal() >= Level.WARN.ordinal()) {
            out.append("  ").append(paint("req " + e.requestId(), DIM));
        }
        if (e.traceId() != null && e.level().ordinal() >= Level.WARN.ordinal()) {
            out.append("  ").append(paint("trace=" + e.traceId(), DIM));
        }
        out.append('\n');
        if (e.error() != null) {
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.add(e.error());
            trace(out, e.error(), "", seen, true);
        }
        return out.toString();
    }

    String request(RequestLog r, Instant time) {
        StringBuilder out = new StringBuilder();
        out.append(paint(TIME.format(time.atZone(zone)), DIM)).append("  ")
            .append(paint(pad(r.method(), LABEL_WIDTH), BOLD)).append(' ')
            .append(column(r.path())).append("  ")
            .append(paint(String.valueOf(r.status()), statusStyle(r.status()))).append("  ")
            .append(paint(padLeft(duration(r.durationNanos()), 8), durationStyle(r.durationNanos())));
        if (r.status() >= 500) {
            out.append("   ").append(paint("req " + r.requestId(), DIM));
            if (r.traceId() != null) {
                out.append("  ").append(paint("trace=" + r.traceId(), DIM));
            }
        } else if (r.detail() != null) {
            out.append("   ").append(paint(r.detail().replace('\n', ' '), DIM));
        }
        return out.append('\n').toString();
    }

    String banner(StartupBanner b) {
        String dot = paint(settings.unicode() ? "  ·  " : "  -  ", DIM);
        StringBuilder out = new StringBuilder("\n  ");
        out.append(paint(settings.unicode() ? "◆" : "*", BOLD, CYAN)).append(' ')
            .append(paint("Black Marlin", BOLD)).append(' ').append(paint(b.version(), DIM));
        if (b.app() != null) {
            out.append(dot).append(paint(b.app(), BOLD));
        }
        out.append(dot).append(paint("ready in " + b.readyMillis() + " ms", GREEN)).append("\n\n");
        int width = b.rows().stream().mapToInt(r -> r.label().length()).max().orElse(0);
        for (StartupBanner.Row row : b.rows()) {
            out.append("    ").append(paint(pad(row.label(), width), DIM)).append("  ");
            String separator = "";
            for (String part : row.parts()) {
                out.append(separator).append(part.startsWith("http") ? paint(part, CYAN) : part);
                separator = paint(settings.unicode() ? " · " : ", ", DIM);
            }
            out.append('\n');
        }
        return out.append('\n').toString();
    }

    // ------------------------------------------------------------------ stack traces

    /**
     * Writes an exception with your frames in full and library frames folded away. The top frame
     * always shows, since it's where things went wrong; without any frames of yours (a library
     * failing on its own) the first few show instead.
     */
    private void trace(StringBuilder out, Throwable t, String label, Set<Throwable> seen, boolean root) {
        out.append(INDENT).append(paint(label, DIM)).append(paint(className(t), RED, BOLD));
        String message = t.getLocalizedMessage();
        if (message != null) {
            out.append(": ").append(indentLines(message));
        }
        out.append('\n');

        StackTraceElement[] frames = t.getStackTrace();
        boolean[] show = new boolean[frames.length];
        boolean anyYours = false;
        for (int i = 0; i < frames.length; i++) {
            show[i] = settings.allFrames() || isYours(frames[i]);
            anyYours |= isYours(frames[i]);
        }
        if (frames.length > 0) {
            show[0] = true;
        }
        if (!anyYours) {
            for (int i = 0; i < Math.min(frames.length, FRAMES_WITHOUT_YOURS); i++) {
                show[i] = true;
            }
        }
        int hidden = 0;
        for (int i = 0; i < frames.length; i++) {
            if (!show[i]) {
                hidden++;
                continue;
            }
            String text = "at " + frame(frames[i]);
            out.append(INDENT).append("  ").append(isYours(frames[i]) ? text : paint(text, DIM)).append('\n');
        }
        if (hidden > 0) {
            String more = (settings.unicode() ? "… " : "... ") + hidden
                + (hidden == 1 ? " more frame" : " more frames");
            if (root) {
                more += " (MARLIN_LOG_FRAMES=all shows them)";
            }
            out.append(INDENT).append("  ").append(paint(more, DIM)).append('\n');
        }

        for (Throwable suppressed : t.getSuppressed()) {
            if (seen.add(suppressed)) {
                trace(out, suppressed, "Suppressed: ", seen, false);
            }
        }
        Throwable cause = t.getCause();
        if (cause != null && seen.add(cause)) {
            trace(out, cause, "Caused by: ", seen, false);
        }
    }

    /** A frame is yours if it's in the app's package, or with no package known, not a library's. */
    private boolean isYours(StackTraceElement frame) {
        String cls = frame.getClassName();
        if (cls.contains("_Wiring")) {
            return false;
        }
        if (!settings.appPackage().isEmpty()) {
            return cls.startsWith(settings.appPackage() + ".");
        }
        return LIBRARY_PACKAGES.stream().noneMatch(cls::startsWith);
    }

    private static String frame(StackTraceElement f) {
        String where;
        if (f.isNativeMethod()) {
            where = "Native Method";
        } else if (f.getFileName() == null) {
            where = "Unknown Source";
        } else {
            where = f.getLineNumber() >= 0 ? f.getFileName() + ":" + f.getLineNumber() : f.getFileName();
        }
        return f.getClassName() + "." + f.getMethodName() + "(" + where + ")";
    }

    /** JDK exception names are short and well known; others keep their package. */
    private static String className(Throwable t) {
        String name = t.getClass().getName();
        return name.startsWith("java.") ? name.substring(name.lastIndexOf('.') + 1) : name;
    }

    // ------------------------------------------------------------------ helpers

    /**
     * A logger name short enough for the column: Marlin's own become {@code marlin.http}, the
     * app's lose the base package ({@code users.UsersService}), others keep their last two parts.
     */
    String shortName(String logger) {
        if (logger.equals("dev.blackmarlin")) {
            return "marlin";
        }
        if (logger.startsWith("dev.blackmarlin.")) {
            return "marlin." + logger.substring("dev.blackmarlin.".length());
        }
        String app = settings.appPackage();
        if (!app.isEmpty() && logger.startsWith(app + ".")) {
            return logger.substring(app.length() + 1);
        }
        int last = logger.lastIndexOf('.');
        return last < 0 ? logger : logger.substring(logger.lastIndexOf('.', last - 1) + 1);
    }

    /** Pads to the shared name column, widening it (up to a limit) for a longer name. */
    private String column(String text) {
        if (text.length() > nameWidth && text.length() <= MAX_NAME_WIDTH) {
            nameWidth = text.length();
        }
        return pad(text, nameWidth);
    }

    static String duration(long nanos) {
        double ms = nanos / 1_000_000.0;
        if (ms < 10) {
            return String.format(Locale.ROOT, "%.1f ms", ms);
        }
        if (ms < 1000) {
            return Math.round(ms) + " ms";
        }
        return String.format(Locale.ROOT, "%.2f s", ms / 1000);
    }

    private static String levelStyle(Level level) {
        return switch (level) {
            case TRACE, OFF -> DIM;
            case DEBUG -> BLUE;
            case INFO -> GREEN;
            case WARN -> YELLOW;
            case ERROR -> RED + ";" + BOLD;
        };
    }

    private static String statusStyle(int status) {
        if (status >= 500) {
            return RED + ";" + BOLD;
        }
        if (status >= 400) {
            return YELLOW;
        }
        return status >= 300 ? CYAN : GREEN;
    }

    private static String durationStyle(long nanos) {
        long ms = nanos / 1_000_000;
        if (ms >= 2000) {
            return RED;
        }
        return ms >= 500 ? YELLOW : DIM;
    }

    private static String indentLines(String text) {
        String trimmed = text.replace("\r\n", "\n").stripTrailing();
        return trimmed.replace("\n", "\n" + INDENT);
    }

    private static String pad(String text, int width) {
        return text.length() >= width ? text : text + " ".repeat(width - text.length());
    }

    private static String padLeft(String text, int width) {
        return text.length() >= width ? text : " ".repeat(width - text.length()) + text;
    }

    private String paint(String text, String... codes) {
        if (!settings.color() || text.isEmpty()) {
            return text;
        }
        return "\u001B[" + String.join(";", codes) + "m" + text + "\u001B[0m";
    }
}
