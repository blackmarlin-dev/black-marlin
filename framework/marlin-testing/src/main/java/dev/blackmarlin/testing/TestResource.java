package dev.blackmarlin.testing;

import dev.blackmarlin.core.config.Config;
import java.util.Map;

/**
 * Something tests need running before the app starts, such as a database in a container.
 * {@link TestApp} finds implementations with {@link java.util.ServiceLoader} on the test
 * classpath ({@code META-INF/services/dev.blackmarlin.testing.TestResource}), so adding a test
 * dependency like {@code marlin-testcontainers} is enough.
 *
 * <p>Start the resource once per JVM and reuse it: every {@code TestApp} calls {@link #start}.
 */
public interface TestResource {

    /**
     * Starts the resource if it isn't running, and returns the config the app needs to use it.
     *
     * @param config the app's config for this test, profiles applied
     * @return config to add, such as {@code db.url}; empty when the resource is turned off
     */
    Map<String, String> start(Config config);
}
