package dev.blackmarlin.core.spi;

import dev.blackmarlin.core.MarlinApp;

/**
 * A programming style: turns the developer's code into routes, middleware and providers in the
 * shared core. Found with {@link java.util.ServiceLoader}.
 *
 * <p><b>Internal until 1.0.</b> The NestJS style ({@code marlin-style-modules}) is built first,
 * then the Express style. The SPI becomes public once both have proven it.
 */
public interface Style {

    String name();

    /** Whether this style can start an app from the given root class. */
    boolean supports(Class<?> root);

    /** Registers providers, routes and middleware for the root on the app. */
    void configure(Class<?> root, MarlinApp app);
}
