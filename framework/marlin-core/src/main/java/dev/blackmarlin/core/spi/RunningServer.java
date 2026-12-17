package dev.blackmarlin.core.spi;

import java.time.Duration;

/** A started engine. */
public interface RunningServer {

    /** The port actually bound, useful when 0 was requested. */
    int port();

    /** Stops accepting requests and waits up to {@code grace} for in-flight ones. */
    void stop(Duration grace);
}
