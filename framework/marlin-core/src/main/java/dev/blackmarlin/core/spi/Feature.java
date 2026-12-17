package dev.blackmarlin.core.spi;

import dev.blackmarlin.core.MarlinApp;

/**
 * An optional capability that installs itself when its module is on the classpath, such as
 * OpenAPI or the Dev UI. Found with {@link java.util.ServiceLoader} when the app starts. A feature
 * decides from config and profiles whether to do anything, so an unused one costs nothing.
 */
public interface Feature {

    String name();

    void install(MarlinApp app);
}
