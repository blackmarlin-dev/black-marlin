package dev.blackmarlin.core.spi;

import java.io.IOException;

/**
 * An HTTP engine, found with {@link java.util.ServiceLoader}. Marlin ships two first-party engines
 * (ADR 0013); this SPI stays internal until 1.0.
 *
 * <p>{@code marlin.server.engine} picks one by {@link #name()}. Without it, the engine with the
 * highest {@link #priority()} on the classpath is used.
 */
public interface Engine {

    /** The name {@code marlin.server.engine} selects, such as {@code jdk} or {@code helidon}. */
    String name();

    /** Breaks ties when several engines are on the classpath; higher wins. */
    default int priority() {
        return 0;
    }

    RunningServer start(ServerOptions options, RequestDispatcher dispatcher) throws IOException;
}
