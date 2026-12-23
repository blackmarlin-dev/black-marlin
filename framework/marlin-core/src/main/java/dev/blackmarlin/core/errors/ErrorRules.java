package dev.blackmarlin.core.errors;

/**
 * The {@code @ErrorStatus} and {@code @NotRetryable} classes of one compiled jar or folder. The
 * build generates one per exception class and lists it in {@code META-INF/services}; the app loads
 * each when it's created.
 */
public interface ErrorRules {

    /**
     * Registers the rules.
     *
     * @param errors the app's error rules
     */
    void register(Errors errors);
}
