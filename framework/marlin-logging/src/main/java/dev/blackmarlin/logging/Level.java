package dev.blackmarlin.logging;

import dev.blackmarlin.core.config.ConfigException;
import java.util.Locale;

/** Severity, lowest first. A logger set to a level shows that level and everything above it. */
enum Level {
    TRACE, DEBUG, INFO, WARN, ERROR, OFF;

    boolean shows(Level event) {
        return this != OFF && event.ordinal() >= ordinal();
    }

    /**
     * Parses a level as written in config.
     *
     * @param key   the config key, for the error message
     * @param value for example {@code debug} or {@code WARN}
     * @return the level
     * @throws ConfigException naming the accepted values
     */
    static Level parse(String key, String value) {
        String v = value.trim().toUpperCase(Locale.ROOT);
        if (v.equals("WARNING")) {
            return WARN;
        }
        for (Level level : values()) {
            if (level.name().equals(v)) {
                return level;
            }
        }
        throw new ConfigException(key + " must be trace, debug, info, warn, error or off, but is '" + value
            + "'. Change it to one of those.");
    }

    static Level of(System.Logger.Level level) {
        return switch (level) {
            case ALL, TRACE -> TRACE;
            case DEBUG -> DEBUG;
            case INFO -> INFO;
            case WARNING -> WARN;
            case ERROR -> ERROR;
            case OFF -> OFF;
        };
    }

    static Level of(java.util.logging.Level level) {
        int v = level.intValue();
        if (v == java.util.logging.Level.OFF.intValue()) {
            return OFF;
        }
        if (v >= java.util.logging.Level.SEVERE.intValue()) {
            return ERROR;
        }
        if (v >= java.util.logging.Level.WARNING.intValue()) {
            return WARN;
        }
        if (v >= java.util.logging.Level.INFO.intValue()) {
            return INFO;
        }
        return v >= java.util.logging.Level.FINE.intValue() ? DEBUG : TRACE;
    }

    java.util.logging.Level toJul() {
        return switch (this) {
            case TRACE -> java.util.logging.Level.FINEST;
            case DEBUG -> java.util.logging.Level.FINE;
            case INFO -> java.util.logging.Level.INFO;
            case WARN -> java.util.logging.Level.WARNING;
            case ERROR -> java.util.logging.Level.SEVERE;
            case OFF -> java.util.logging.Level.OFF;
        };
    }
}
