package dev.blackmarlin.core.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Adds secret values to config, above the YAML files and below {@code .env}, environment variables
 * and command-line flags. Every key a source adds is masked wherever config is shown.
 *
 * <p>Core reads secret files itself ({@code marlin.secrets.dirs}, and {@code /run/secrets} when it
 * exists). Modules add other sources through {@link java.util.ServiceLoader}: marlin-secrets
 * decrypts the age-encrypted {@code secrets-<profile>.yml}. A source runs at startup and again on
 * every reload.
 */
public interface SecretSource {

    /**
     * Adds this source's values.
     *
     * @param context where the app runs and the settings read so far
     * @param sink    receives each key and value
     * @throws ConfigException when the source is configured but can't be read; the message names
     *                         the fix
     */
    void load(Context context, Sink sink);

    /**
     * How often to read this source again for changes, for a store outside the app such as Vault.
     * Each poll is a reload: new values are checked, then applied all at once, and keys no
     * {@code Live} component or watcher reads are reported as needing a restart.
     *
     * @param context where the app runs and its settings
     * @return the interval, or empty when only reloads read the source (the default)
     */
    default Optional<java.time.Duration> poll(Context context) {
        return Optional.empty();
    }

    /**
     * What a source can see while config loads.
     *
     * @param workingDir the folder {@code ./config} is read from
     * @param profiles   the active profiles, in order
     * @param loader     the class loader the YAML files come from
     * @param setting    a setting from the flags, environment, {@code .env} or YAML files, in that
     *                   order, such as {@code marlin.secrets.key-file}
     */
    record Context(Path workingDir, List<String> profiles, ClassLoader loader, Function<String, Optional<String>> setting) {
    }

    /** Receives a source's values. */
    interface Sink {

        /**
         * Sets a key.
         *
         * @param key    the config key, such as {@code payments.api-key}
         * @param value  the value
         * @param source where it came from, for {@code marlin config} and messages, such as
         *               {@code secrets-prod.yml}
         */
        void put(String key, String value, String source);

        /**
         * Sets a value named like an environment variable, such as {@code DB_PASSWORD}: it sets
         * {@code db.password}, or any key whose variable has that name, as a secret file named so
         * would. The environment and {@code .env} still win.
         *
         * @param name   the variable's name; matched in upper case with {@code -} as {@code _}
         * @param value  the value
         * @param source where it came from
         */
        void putVariable(String name, String value, String source);
    }
}
