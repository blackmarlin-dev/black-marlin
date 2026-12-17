package dev.blackmarlin.core;

/**
 * Implement on a provider to run code when the app starts or stops. {@code onStart} runs in
 * registration order after the server is listening; {@code onStop} runs in reverse order during
 * graceful shutdown.
 */
public interface Lifecycle {

    default void onStart() throws Exception {
    }

    default void onStop() throws Exception {
    }
}
