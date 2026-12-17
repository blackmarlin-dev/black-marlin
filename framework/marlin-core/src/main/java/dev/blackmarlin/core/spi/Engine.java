package dev.blackmarlin.core.spi;

import java.io.IOException;

/**
 * An HTTP engine. Found with {@link java.util.ServiceLoader}; the first one on the classpath is
 * used. Internal until 1.0: engines aren't user-swappable, and v1 ships one.
 */
public interface Engine {

    String name();

    RunningServer start(ServerOptions options, RequestDispatcher dispatcher) throws IOException;
}
