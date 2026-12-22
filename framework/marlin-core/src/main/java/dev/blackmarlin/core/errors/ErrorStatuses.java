package dev.blackmarlin.core.errors;

/**
 * The {@code @ErrorStatus} classes of one compiled jar or folder. The build generates one and
 * lists it in {@code META-INF/services}; the app loads each when it starts.
 */
public interface ErrorStatuses {

    /**
     * Registers the statuses.
     *
     * @param errors the app's error answers
     */
    void register(Errors errors);
}
