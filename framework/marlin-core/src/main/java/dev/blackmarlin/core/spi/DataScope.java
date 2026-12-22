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

    /**
     * Runs work in a scope that {@link #dataScope()} returned earlier, such as one carried by a
     * message to the instance that handles it. Without a scope (null), the work runs as it is.
     * Implementations that don't recognise the scope run the work unscoped.
     *
     * @param scope a value {@link #dataScope()} returned, or null
     * @param work  the work
     * @return what the work returns
     * @throws Exception what the work throws
     */
    default <T> T runIn(String scope, java.util.concurrent.Callable<T> work) throws Exception {
        return work.call();
    }

    /**
     * The scopes an app provides as one, such as marlin-data's {@code Tenants} beside
     * marlin-mongo's {@code MongoTenants}: null for none, the scope itself for one.
     *
     * @param scopes the provided scopes
     * @return one scope covering them all, or null
     */
    static DataScope combine(java.util.List<? extends DataScope> scopes) {
        if (scopes.isEmpty()) {
            return null;
        }
        return scopes.size() == 1 ? scopes.getFirst() : new CombinedDataScope(scopes);
    }
}
