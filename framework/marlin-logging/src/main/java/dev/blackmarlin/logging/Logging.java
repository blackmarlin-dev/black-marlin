package dev.blackmarlin.logging;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.RequestScope;
import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.io.PrintStream;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;

/**
 * Where every log call ends up: holds the settings, renders under one lock so lines never
 * interleave, and writes to standard output. Errors go to standard output too, so the console
 * shows everything in order.
 */
final class Logging {

    private static final Object LOCK = new Object();
    private static volatile LogSettings settings = LogSettings.fromEnvironment();
    /** Bumped on every {@link #configure}, so loggers know to look their level up again. */
    private static volatile int generation;
    private static Renderer renderer = Renderer.forSettings(null, settings, ZoneId.systemDefault());
    private static boolean julBridged;
    /** java.util.logging keeps loggers weakly; these hold the ones we set levels on. */
    private static final List<java.util.logging.Logger> julLevelled = new ArrayList<>();

    private Logging() {
    }

    static LogSettings settings() {
        return settings;
    }

    static int generation() {
        return generation;
    }

    static void configure(LogSettings next) {
        synchronized (LOCK) {
            settings = next;
            renderer = Renderer.forSettings(renderer, next, ZoneId.systemDefault());
            generation++;
            if (julBridged) {
                applyJulLevels(next);
            }
        }
    }

    static void log(Level level, String logger, String message, Throwable error,
                    List<Map.Entry<String, Object>> keyValues) {
        log(level, logger, message, error, keyValues, 0);
    }

    /** As above, where the message already shows the first {@code inMessage} key-values. */
    static void log(Level level, String logger, String message, Throwable error,
                    List<Map.Entry<String, Object>> keyValues, int inMessage) {
        var trace = dev.blackmarlin.core.tracing.TraceContext.current().orElse(null);
        LogEvent event = new LogEvent(Instant.now(), level, logger, message, error, keyValues, currentRequestId(),
            threadName(), inMessage, trace == null ? null : trace.traceId(), trace == null ? null : trace.spanId());
        RecentLogs.add(event);
        write(() -> renderer.event(event), message);
    }

    static void request(Level level, RequestLog request) {
        Instant now = Instant.now();
        write(() -> renderer.request(level, request, now), request.toString());
    }

    static void banner(StartupBanner banner) {
        Instant now = Instant.now();
        write(() -> renderer.banner(banner, now), banner.toString());
    }

    /** Virtual threads have no name, so they're shown by id. */
    private static String threadName() {
        Thread t = Thread.currentThread();
        String name = t.getName();
        if (!name.isEmpty()) {
            return name;
        }
        return (t.isVirtual() ? "virtual-" : "thread-") + t.threadId();
    }

    private static void write(Supplier<String> render, String fallback) {
        synchronized (LOCK) {
            String text;
            try {
                text = render.get();
            } catch (RuntimeException e) {
                // A broken toString() in a logged value mustn't lose the line or crash the caller.
                text = renderer.unformattable(fallback, e);
            }
            PrintStream out = System.out;
            out.print(text);
            out.flush();
        }
    }

    private static String currentRequestId() {
        return RequestScope.find().map(Context::requestId).orElse(null);
    }

    /**
     * Sends java.util.logging output here too, replacing its default two-line console format.
     * Libraries that log through JUL then look like everything else.
     */
    static void bridgeJul() {
        synchronized (LOCK) {
            if (julBridged) {
                return;
            }
            julBridged = true;
            java.util.logging.Logger root = java.util.logging.Logger.getLogger("");
            for (Handler handler : root.getHandlers()) {
                if (handler instanceof ConsoleHandler) {
                    root.removeHandler(handler);
                }
            }
            root.addHandler(new JulBridge());
            applyJulLevels(settings);
        }
    }

    /** JUL filters before handlers see a record, so its levels must match ours. */
    private static void applyJulLevels(LogSettings s) {
        julLevelled.forEach(l -> l.setLevel(null));
        julLevelled.clear();
        java.util.logging.Logger.getLogger("").setLevel(s.root().toJul());
        s.levels().forEach((prefix, level) -> {
            java.util.logging.Logger logger = java.util.logging.Logger.getLogger(prefix);
            logger.setLevel(level.toJul());
            julLevelled.add(logger);
        });
    }
}
