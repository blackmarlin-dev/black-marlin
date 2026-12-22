package dev.blackmarlin.core.tx;

/**
 * Runs work in a transaction. {@code @Transactional} methods call this through their generated
 * subclass; marlin-data's {@code Db} implements it.
 *
 * <p>Calls nest: work started while a transaction is open on this thread joins it, and only the
 * outermost call commits or rolls back.
 */
public interface Transactions {

    /** Called when a generated transactional provider is created, so stores can validate support early. */
    default void verifyAvailable() {}

    /**
     * Runs {@code work} in a transaction, or in the current one if there is one. Commits when the
     * outermost work returns; rolls back when it throws anything, then rethrows.
     *
     * @param <T>  the result type
     * @param <X>  the checked exception the work may throw
     * @param work the work
     * @return the work's result
     * @throws X what the work threw
     */
    <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X;

    /**
     * Runs {@code action} once the current transaction commits, or now when no transaction is
     * open on this thread. It never runs if the transaction rolls back. Use it for side effects
     * that must not happen for rolled-back work, such as handing a job to a queue.
     *
     * <p>Actions run on the committing thread, in the order they were added. One that throws is
     * logged; the others still run, and the commit stands.
     *
     * @param action what to run after the commit
     */
    default void afterCommit(Runnable action) {
        action.run();
    }

    /**
     * Whether a transaction is open on this thread, such as inside a {@code @Transactional}
     * method. Caches use it to leave uncommitted data alone.
     *
     * @return true inside a transaction
     */
    default boolean active() {
        return false;
    }

    /**
     * Work to run in a transaction.
     *
     * @param <T> the result type
     * @param <X> the checked exception it may throw
     */
    @FunctionalInterface
    interface Work<T, X extends Throwable> {
        T run() throws X;
    }
}
