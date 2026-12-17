package dev.blackmarlin.core;

import dev.blackmarlin.core.spi.RunningServer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/** A started app. */
public final class RunningApp {

    private final RunningServer server;
    private final String host;
    private final Runnable onStop;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final Duration grace;
    private volatile boolean stopping;

    RunningApp(RunningServer server, String host, Duration grace, Runnable onStop) {
        this.server = server;
        this.host = host;
        this.grace = grace;
        this.onStop = onStop;
    }

    public int port() {
        return server.port();
    }

    /** Base URL for local calls, for example {@code http://localhost:8080}. */
    public String url() {
        String h = host.equals("0.0.0.0") || host.equals("::") ? "localhost" : host;
        return "http://" + h + ":" + port();
    }

    /** Stops gracefully: no new requests, in-flight ones finish within the grace period. */
    public synchronized void stop() {
        if (stopping) {
            return;
        }
        stopping = true;
        try {
            server.stop(grace);
            onStop.run();
        } finally {
            stopped.countDown();
        }
    }

    /** Blocks until the app stops. */
    public void await() throws InterruptedException {
        stopped.await();
    }
}
