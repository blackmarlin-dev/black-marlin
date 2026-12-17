package dev.blackmarlin.core.config;

/** Thrown at startup when configuration is missing or invalid. The message names the fix. */
public class ConfigException extends RuntimeException {

    public ConfigException(String message) {
        super(message);
    }

    public ConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
