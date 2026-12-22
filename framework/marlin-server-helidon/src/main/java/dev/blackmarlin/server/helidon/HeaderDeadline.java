package dev.blackmarlin.server.helidon;

import dev.blackmarlin.core.spi.Refusals;
import dev.blackmarlin.core.spi.ServerLimits;
import io.helidon.http.Headers;
import io.helidon.http.HttpPrologue;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.http1.Http1ConnectionListener;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code marlin.server.header-timeout} on Helidon, which has no deadline for a request's headers:
 * a connection whose headers haven't all arrived that long after its request line is aborted.
 * Helidon's idle timeout covers the wait for the request line itself.
 */
final class HeaderDeadline implements Http1ConnectionListener {

    private final long timeoutNanos;
    private final String timeout;
    private final Map<ConnectionContext, Long> waiting = new ConcurrentHashMap<>();
    private volatile Thread sweeper;

    HeaderDeadline(Duration timeout) {
        this.timeoutNanos = timeout.toNanos();
        this.timeout = Refusals.format(timeout);
    }

    @Override
    public void prologue(ConnectionContext ctx, HttpPrologue prologue) {
        waiting.put(ctx, System.nanoTime());
    }

    @Override
    public void headers(ConnectionContext ctx, Headers headers) {
        waiting.remove(ctx);
    }

    void start() {
        long period = Math.clamp(timeoutNanos / 4, 10_000_000L, 1_000_000_000L);
        sweeper = Thread.ofVirtual().name("marlin-header-timeout").start(() -> {
            while (true) {
                try {
                    Thread.sleep(Duration.ofNanos(period));
                } catch (InterruptedException e) {
                    return;
                }
                long now = System.nanoTime();
                waiting.forEach((ctx, since) -> {
                    if (now - since > timeoutNanos && waiting.remove(ctx, since)) {
                        Refusals.log(ServerLimits.HEADER_TIMEOUT, "a client took longer than " + timeout + " to send its headers");
                        try {
                            ctx.abortSocket();
                        } catch (RuntimeException ignored) {
                            // Already closed.
                        }
                    }
                });
            }
        });
    }

    void stop() {
        Thread thread = sweeper;
        if (thread != null) {
            thread.interrupt();
        }
        waiting.clear();
    }
}
