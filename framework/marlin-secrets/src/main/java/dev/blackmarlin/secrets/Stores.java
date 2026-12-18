package dev.blackmarlin.secrets;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.SecretSource;
import java.time.Duration;
import java.util.Optional;
import tools.jackson.databind.JsonNode;

/** What the secret stores share: how a field becomes a key, and how often they're read again. */
final class Stores {

    /** How often a store is read again unless its {@code poll} setting says otherwise. */
    static final Duration DEFAULT_POLL = Duration.ofMinutes(5);

    private Stores() {
    }

    /**
     * A field named like a key ({@code payments.api-key}) sets that key; any other name
     * ({@code DB_PASSWORD}) is matched like an environment variable, as secret files are.
     */
    static void set(SecretSource.Sink sink, String name, JsonNode value, String source) {
        set(sink, name, value.isString() ? value.asString() : value.toString(), source);
    }

    static void set(SecretSource.Sink sink, String name, String value, String source) {
        if (name.contains(".")) {
            sink.put(name, value, source);
        } else {
            sink.putVariable(name, value, source);
        }
    }

    /** The store's {@code poll} setting; {@code 0} turns polling off. */
    static Optional<Duration> poll(SecretSource.Context context, String setting) {
        Optional<String> text = context.setting().apply(setting).map(String::strip).filter(p -> !p.isEmpty());
        if (text.isEmpty()) {
            return Optional.of(DEFAULT_POLL);
        }
        if (text.get().equals("0")) {
            return Optional.empty();
        }
        try {
            return Optional.of(Config.parseDuration(text.get())).filter(Duration::isPositive);
        } catch (RuntimeException e) {
            throw new ConfigException(setting + " is '" + text.get() + "', not a duration. Write it like 5m, 30s or 1h,"
                + " or 0 to read the store only at startup and on reloads.", e);
        }
    }
}
