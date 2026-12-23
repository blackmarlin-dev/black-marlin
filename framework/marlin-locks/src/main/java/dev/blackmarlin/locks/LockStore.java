package dev.blackmarlin.locks;

import java.time.Duration;
import java.util.Optional;

/**
 * Where locks live: {@link DatabaseLocks} (Postgres), {@link MongoLocks}, {@link RedisLocks} or
 * {@link MemoryLocks}. Each lock is a lease with a fencing token that grows with every new
 * holder. Implement it for another store; {@link Locks} does the waiting and the renewing.
 */
public interface LockStore {

    /**
     * Takes {@code name} for {@code owner} until the lease runs out, when no one holds it or the
     * holder's lease has lapsed.
     *
     * @param name  the lock
     * @param owner who takes it, unique per acquisition
     * @param lease how long it's held without renewing
     * @return the new fencing token, greater than any before for this name; or -1 when another holds it
     */
    long tryAcquire(String name, String owner, Duration lease);

    /**
     * Extends the lease, when {@code owner} still holds the lock with {@code token}.
     *
     * @return false when another instance has taken it since
     */
    boolean renew(String name, String owner, long token, Duration lease);

    /** Gives the lock up, when {@code owner} still holds it with {@code token}. The token is kept. */
    void release(String name, String owner, long token);

    /**
     * Who holds {@code name} now, for the Dev UI. Stores that can't tell return empty.
     *
     * @return the holder, or empty when the lock is free
     */
    default Optional<LockHolder> holder(String name) {
        return Optional.empty();
    }
}
