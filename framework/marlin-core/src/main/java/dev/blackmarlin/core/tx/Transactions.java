package dev.blackmarlin.core.tx;

/**
 * Runs work in a transaction. {@code @Transactional} methods call this through their generated
 * subclass; marlin-data's {@code Db} implements it.
 *
 * <p>Calls nest: work started while a transaction is open on this thread joins it, and only the
 * outermost call commits or rolls back.
 */
public interface Transactions {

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
