package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Ends request bodies that stop arriving: a read blocked for longer than
 * {@code marlin.server.read-timeout} has its thread interrupted, which closes the socket under a
 * virtual thread, and the request ends with 408. One sweeper thread serves every request; a read
 * costs two volatile writes and an uncontended lock.
 */
final class ReadWatch {

    static final String KEY = "marlin.server.read-timeout";
    static final Duration DEFAULT = Duration.ofSeconds(30);

    /** Watches nothing: for pipelines built without a config, and a timeout of 0. */
    static final ReadWatch NONE = new ReadWatch(Duration.ZERO);

    private final Duration timeout;
    private final long timeoutNanos;
    private final Set<LimitedInputStream> watched = ConcurrentHashMap.newKeySet();
    private Thread sweeper;

    ReadWatch(Duration timeout) {
        this.timeout = timeout;
        this.timeoutNanos = timeout.toNanos();
    }

    static ReadWatch from(Config config) {
        Duration timeout = config.getDuration(KEY, DEFAULT);
        if (timeout.isNegative()) {
            throw new IllegalArgumentException(KEY + " can't be negative: set a duration such as 30s, or 0 to wait forever.");
        }
        return timeout.isZero() ? NONE : new ReadWatch(timeout);
    }

    Duration timeout() {
        return timeout;
    }

    boolean enabled() {
        return timeoutNanos > 0;
    }

    void watch(LimitedInputStream stream) {
        if (!enabled()) {
            return;
        }
        watched.add(stream);
        if (sweeper == null) {
            startSweeper();
        }
    }

    void release(LimitedInputStream stream) {
        watched.remove(stream);
    }

    private synchronized void startSweeper() {
        if (sweeper != null) {
            return;
        }
        long period = Math.clamp(timeoutNanos / 4, 10_000_000L, 1_000_000_000L);
        sweeper = Thread.ofVirtual().name("marlin-read-timeout").start(() -> {
            while (true) {
                try {
                    Thread.sleep(Duration.ofNanos(period));
                } catch (InterruptedException e) {
                    return;
                }
                long now = System.nanoTime();
                for (LimitedInputStream stream : watched) {
                    stream.interruptIfStalled(now, timeoutNanos);
                }
            }
        });
    }
}
