package dev.blackmarlin.core.spi;

/**
 * Which slice of the data the current work sees, such as the tenant. Caches key their entries by
 * it, so one tenant never gets another's results. marlin-data's {@code Tenants} implements it.
 */
public interface DataScope {

    /**
     * The current scope as text, or null when the work isn't scoped, such as a request without a
     * tenant. Work that sees every scope at once returns a value of its own.
     */
    String dataScope();
}
