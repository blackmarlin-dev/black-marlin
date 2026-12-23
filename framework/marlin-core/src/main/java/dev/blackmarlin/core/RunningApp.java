package dev.blackmarlin.core;

import dev.blackmarlin.core.spi.RunningServer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.function.IntSupplier;

/** A started app. */
public final class RunningApp {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin");

    private final RunningServer server;
    private final String engine;
    private final String host;
    private final Duration grace;
    private final Duration drainDelay;
    private final Runnable markStopping;
    private final IntSupplier inFlight;
    private final Runnable onStop;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile boolean stopping;

    RunningApp(RunningServer server, String engine, String host, Duration grace, Duration drainDelay, Runnable markStopping,
               IntSupplier inFlight, Runnable onStop) {
        this.server = server;
        this.engine = engine;
        this.host = host;
        this.grace = grace;
        this.drainDelay = drainDelay;
        this.markStopping = markStopping;
        this.inFlight = inFlight;
        this.onStop = onStop;
    }

    /** The HTTP engine serving the app, such as {@code helidon} or {@code jdk}. */
    public String engine() {
        return engine;
    }

    public int port() {
        return server.port();
    }

    /** Base URL for local calls, for example {@code http://localhost:6275}. */
    public String url() {
        String h = host.equals("0.0.0.0") || host.equals("::") ? "localhost" : host;
        return "http://" + h + ":" + port();
    }

    /**
     * Stops gracefully, as on Ctrl+C or SIGTERM:
     *
     * <ol>
     *   <li>{@code /health/ready} starts answering 503, so load balancers stop sending traffic, and
     *       {@link MarlinApp#onShutdown} tasks run, such as leaving a service registry.</li>
     *   <li>After {@code marlin.server.drain-delay} (default 0), the server stops accepting
     *       connections.</li>
     *   <li>Requests in progress get up to {@code marlin.server.shutdown-grace} (default 10 s) to
     *       finish.</li>
     *   <li>Providers' {@link Lifecycle#onStop()} run, in reverse order, closing pools and clients.</li>
     * </ol>
     */
    public synchronized void stop() {
        if (stopping) {
            return;
        }
        stopping = true;
        long start = System.nanoTime();
        try {
            markStopping.run();
            if (!drainDelay.isZero() && !drainDelay.isNegative()) {
                LOG.log(System.Logger.Level.INFO, "Shutting down: waiting " + human(drainDelay)
                    + " (marlin.server.drain-delay) for load balancers to see /health/ready go down");
                sleep(drainDelay);
            }
            int busy = inFlight.getAsInt();
            if (busy > 0) {
                LOG.log(System.Logger.Level.INFO, "Shutting down: finishing " + busy + (busy == 1 ? " request" : " requests")
                    + " (up to " + human(grace) + ")");
            }
            server.stop(grace);
            int cut = inFlight.getAsInt();
            if (cut > 0) {
                LOG.log(System.Logger.Level.WARNING, cut + (cut == 1 ? " request was" : " requests were")
                    + " still running when the " + human(grace) + " grace period ended. Raise marlin.server.shutdown-grace"
                    + " if requests need longer to finish.");
            }
            onStop.run();
            LOG.log(System.Logger.Level.INFO, "Stopped in " + (System.nanoTime() - start) / 1_000_000 + " ms");
        } finally {
            stopped.countDown();
        }
    }

    /** Blocks until the app stops. */
    public void await() throws InterruptedException {
        stopped.await();
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String human(Duration d) {
        long ms = d.toMillis();
        return ms % 1000 == 0 ? ms / 1000 + " s" : ms + " ms";
    }
}
