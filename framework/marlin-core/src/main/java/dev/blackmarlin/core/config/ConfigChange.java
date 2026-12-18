package dev.blackmarlin.core.config;

/**
 * How a component takes new values for keys it read at startup, such as a rotated database
 * password, registered with {@link Config#watch}. Keys with a watcher change without a restart.
 *
 * <p>A reload calls {@link #check} on every watcher whose keys changed before anything changes. If
 * one throws, the reload is rejected and nothing changes, as when a {@code @Config} record fails.
 * Then {@link Live} values change, then every watcher's {@link #apply} runs.
 */
public interface ConfigChange {

    /**
     * Confirms the new values work, such as signing in with a new password, without using them yet.
     *
     * @param fresh the config after the reload
     * @throws Exception when they don't; the message says what failed and is shown in the rejection
     */
    default void check(Config fresh) throws Exception {
    }

    /**
     * Starts using the new values.
     *
     * @param fresh the config after the reload
     */
    void apply(Config fresh);
}
