package dev.blackmarlin.core.spi;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Logs requests the server refused because of one of its limits, naming the setting to raise. The
 * first refusal for a setting is logged at once, then at most one line a minute with how many
 * there were, so a flood of bad requests can't flood the log.
 */
public final class Refusals {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.server");
    private static final long QUIET_NANOS = Duration.ofMinutes(1).toNanos();
    private static final Map<String, Window> WINDOWS = new ConcurrentHashMap<>();

    private Refusals() {
    }

    private static final class Window {
        final AtomicLong since = new AtomicLong(System.nanoTime() - QUIET_NANOS - 1);
        final AtomicLong count = new AtomicLong();
    }

    /**
     * Records a refusal.
     *
     * @param setting the {@code marlin.server.*} key whose limit refused the request
     * @param what    what the client did, such as "headers larger than 8KB"
     */
    public static void log(String setting, String what) {
        Window window = WINDOWS.computeIfAbsent(setting, k -> new Window());
        long refused = window.count.incrementAndGet();
        long now = System.nanoTime();
        long last = window.since.get();
        if (now - last > QUIET_NANOS && window.since.compareAndSet(last, now)) {
            window.count.addAndGet(-refused);
            String times = refused == 1 ? "a request" : refused + " requests in the last minute, the latest";
            LOG.log(System.Logger.Level.WARNING, "Refused " + times + ": " + what
                + ". If real clients send this, raise " + setting + ".");
        }
    }

    /** A duration as the config files write it: {@code 30s}, {@code 500ms}, {@code 2m}. */
    public static String format(Duration duration) {
        long ms = duration.toMillis();
        if (ms % 60_000 == 0 && ms > 0) {
            return ms / 60_000 + "m";
        }
        if (ms % 1000 == 0) {
            return ms / 1000 + "s";
        }
        return ms + "ms";
    }
}
