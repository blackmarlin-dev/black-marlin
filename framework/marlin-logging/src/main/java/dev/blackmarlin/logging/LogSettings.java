package dev.blackmarlin.logging;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.io.Console;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.Function;

/**
 * How logs are filtered and drawn. Read from, highest first: system properties
 * ({@code -Dmarlin.log.level=debug}), environment variables ({@code MARLIN_LOG_LEVEL}), then the
 * app's config ({@code marlin.log.level} in application.yml).
 *
 * @param root       the level for loggers without their own
 * @param levels     levels by logger name prefix, from {@code marlin.log.levels.<prefix>}
 * @param color      whether to write ANSI colours
 * @param unicode    whether the output can show symbols such as {@code ◆}
 * @param allFrames  whether to print every stack frame instead of folding library frames
 * @param appPackage the app's base package, so its frames stand out; empty when unknown
 * @param json       whether to write one JSON object per line instead of text, from {@code marlin.log.format}
 */
record LogSettings(Level root, Map<String, Level> levels, boolean color, boolean unicode, boolean allFrames,
                   String appPackage, boolean json) {

    static final String LEVEL = "marlin.log.level";
    static final String LEVELS = "marlin.log.levels.";
    static final String COLOR = "marlin.log.color";
    static final String FRAMES = "marlin.log.frames";
    static final String FORMAT = "marlin.log.format";

    /**
     * Libraries that log routine detail at INFO, quieted unless the app sets a level for them or
     * a package above them. Flyway prints its edition and release notes link; Testcontainers prints
 * every image layer it pulls.
     */
    static final Map<String, Level> QUIET_LIBRARIES = Map.of(
        "org.flywaydb", Level.WARN,
        "org.testcontainers", Level.WARN,
        // Warns, with a stack trace, about each Docker location it tries before the one that works.
        "org.testcontainers.dockerclient", Level.ERROR,
        // Testcontainers' per-container loggers, such as tc.postgres:17-alpine.
        "tc", Level.WARN,
        "com.github.dockerjava", Level.WARN,
        // Helidon's feature list and per-socket lines; Marlin's banner says what's listening.
        "io.helidon", Level.WARN,
        // The Kafka client's full config, version and metrics lines for each producer, consumer
        // and admin client it opens. Connection trouble is logged at WARN, so it still shows.
        "org.apache.kafka", Level.WARN);

    LogSettings {
        levels = Map.copyOf(levels);
    }

    /** Text settings. */
    LogSettings(Level root, Map<String, Level> levels, boolean color, boolean unicode, boolean allFrames,
                String appPackage) {
        this(root, levels, color, unicode, allFrames, appPackage, false);
    }

    /** The level for a logger: its longest configured prefix, or the root level. */
    Level levelFor(String logger) {
        String best = null;
        for (String prefix : levels.keySet()) {
            boolean matches = logger.equals(prefix)
                || logger.startsWith(prefix) && logger.charAt(prefix.length()) == '.';
            if (matches && (best == null || prefix.length() > best.length())) {
                best = prefix;
            }
        }
        return best == null ? root : levels.get(best);
    }

    /**
     * Settings from system properties and environment variables, used until the app's config is
     * read. A bad value falls back to the default here; reading the config reports it.
     */
    static LogSettings fromEnvironment() {
        try {
            return resolve(key -> Optional.empty(), List.of(), "", System.getenv(), System.getProperties(),
                isTerminal(), isUtf8());
        } catch (ConfigException e) {
            return new LogSettings(Level.INFO, Map.of(), false, isUtf8(), false, "");
        }
    }

    /** Settings for a started app, with its config and base package. */
    static LogSettings fromConfig(Config config, String appPackage) {
        return resolve(config::get, config.sources().keySet(), appPackage, System.getenv(), System.getProperties(),
            isTerminal(), isUtf8());
    }

    static LogSettings resolve(Function<String, Optional<String>> config, Collection<String> configKeys,
                               String appPackage, Map<String, String> env, Properties props,
                               boolean terminal, boolean utf8) {
        Function<String, Optional<String>> lookup = key -> {
            String fromProps = props.getProperty(key);
            if (fromProps != null && !fromProps.isBlank()) {
                return Optional.of(fromProps);
            }
            String fromEnv = env.get(envName(key));
            if (fromEnv != null && !fromEnv.isBlank()) {
                return Optional.of(fromEnv);
            }
            return config.apply(key);
        };

        Level root = lookup.apply(LEVEL).map(v -> Level.parse(LEVEL, v)).orElse(Level.INFO);

        List<String> levelKeys = new ArrayList<>(configKeys);
        props.stringPropertyNames().forEach(levelKeys::add);
        Map<String, Level> levels = new LinkedHashMap<>();
        for (String key : levelKeys) {
            if (key.startsWith(LEVELS) && key.length() > LEVELS.length()) {
                Optional<String> value = lookup.apply(key);
                if (value.isPresent()) {
                    levels.put(key.substring(LEVELS.length()), Level.parse(key, value.get()));
                }
            }
        }

        // Only the app's own levels override a default; comparing with defaults added in this loop
        // would let org.testcontainers hide org.testcontainers.dockerclient, depending on map order.
        Set<String> configuredPrefixes = Set.copyOf(levels.keySet());
        QUIET_LIBRARIES.forEach((library, level) -> {
            boolean configured = configuredPrefixes.stream()
                .anyMatch(p -> library.equals(p) || library.startsWith(p + "."));
            if (!configured) {
                levels.put(library, level);
            }
        });

        String format = lookup.apply(FORMAT).orElse("text").trim().toLowerCase(Locale.ROOT);
        if (!format.equals("text") && !format.equals("json")) {
            throw new ConfigException(FORMAT + " must be text or json, but is '" + format
                + "'. Use text for readable console lines, or json for one JSON object per line.");
        }

        String colorMode = lookup.apply(COLOR).orElse("auto").trim().toLowerCase(Locale.ROOT);
        boolean color = switch (colorMode) {
            case "always" -> true;
            case "never" -> false;
            case "auto" -> autoColor(env, terminal);
            default -> throw new ConfigException(COLOR + " must be auto, always or never, but is '" + colorMode
                + "'. Change it to one of those.");
        };

        String frames = lookup.apply(FRAMES).orElse("yours").trim().toLowerCase(Locale.ROOT);
        if (!frames.equals("yours") && !frames.equals("all")) {
            throw new ConfigException(FRAMES + " must be yours or all, but is '" + frames
                + "'. Use yours to fold library frames, or all to print every frame.");
        }
        return new LogSettings(root, levels, color, utf8, frames.equals("all"), appPackage, format.equals("json"));
    }

    /** Colour for a terminal, following the NO_COLOR and FORCE_COLOR conventions. */
    static boolean autoColor(Map<String, String> env, boolean terminal) {
        if (isSet(env.get("NO_COLOR"))) {
            return false;
        }
        String force = isSet(env.get("FORCE_COLOR")) ? env.get("FORCE_COLOR") : env.get("CLICOLOR_FORCE");
        if (isSet(force) && !force.equals("0")) {
            return true;
        }
        return terminal && !"dumb".equals(env.get("TERM"));
    }

    private static boolean isSet(String value) {
        return value != null && !value.isEmpty();
    }

    static String envName(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    private static boolean isTerminal() {
        Console console = System.console();
        return console != null && console.isTerminal();
    }

    private static boolean isUtf8() {
        return StandardCharsets.UTF_8.equals(System.out.charset());
    }
}
