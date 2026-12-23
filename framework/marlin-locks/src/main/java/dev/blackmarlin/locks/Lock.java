package dev.blackmarlin.locks;

import java.time.Duration;
import java.util.concurrent.ScheduledFuture;

/**
 * A held lock, from {@link Locks#acquire} or {@link Locks#tryAcquire}. It's renewed in the
 * background at a third of its lease and released on {@link #close()}; use it in
 * try-with-resources.
 *
 * <p>A lock across processes is a lease: a pause longer than the lease (garbage collection, a
 * slow disk) lets another instance take over. {@link #isHeld()} turns false once that may have
 * happened, so check it between steps of long work; and pass {@link #token()} to what you write,
 * so it can refuse a late write from an old holder.
 */
public final class Lock implements AutoCloseable {

    private final Locks locks;
    private final String name;
    private final String owner;
    private final long token;
    private final Duration lease;
    private volatile long renewedAt;
    private volatile boolean lost;
    private volatile boolean released;
    private volatile ScheduledFuture<?> renewal;

    Lock(Locks locks, String name, String owner, long token, Duration lease, long acquiredAt) {
        this.locks = locks;
        this.name = name;
        this.owner = owner;
        this.token = token;
        this.lease = lease;
        this.renewedAt = acquiredAt;
    }

    /** The lock's name. */
    public String name() {
        return name;
    }

    /**
     * The fencing token: it grows each time any instance takes this lock. Store it with what the
     * lock protects, and refuse a write whose token is lower than the one stored, such as
     * {@code update orders set ..., lock_token = ? where id = ? and lock_token < ?}.
     *
     * @return the token
     */
    public long token() {
        return token;
    }

    /**
     * Whether this instance still holds the lock: false once it's released, another instance has
     * taken it, or renewing has failed for a whole lease.
     *
     * @return true while held
     */
    public boolean isHeld() {
        return !released && !lost && System.nanoTime() - renewedAt < lease.toNanos();
    }

    /** Releases the lock, so another instance can take it at once. Safe to call twice. */
    @Override
    public void close() {
        if (released) {
            return;
        }
        released = true;
        ScheduledFuture<?> scheduled = renewal;
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        locks.release(this);
    }

    String owner() {
        return owner;
    }

    /** How long the lock lasts without renewal. */
    public Duration lease() {
        return lease;
    }

    void renewing(ScheduledFuture<?> renewal) {
        this.renewal = renewal;
    }

    /** One renewal: extends the lease, or marks the lock lost. */
    void renew(LockStore store) {
        if (released || lost) {
            return;
        }
        long started = System.nanoTime();
        try {
            if (store.renew(name, owner, token, lease)) {
                renewedAt = started;
                return;
            }
            lost = true;
        } catch (RuntimeException e) {
            // The store may be back before the lease runs out; isHeld() turns false if it isn't.
            System.getLogger(Lock.class.getName()).log(System.Logger.Level.WARNING, "Couldn't renew lock " + name + ": "
                + e.getMessage(), e);
            if (System.nanoTime() - renewedAt >= lease.toNanos()) {
                lost = true;
            }
        }
        if (lost) {
            ScheduledFuture<?> scheduled = renewal;
            if (scheduled != null) {
                scheduled.cancel(false);
            }
            System.getLogger(Lock.class.getName()).log(System.Logger.Level.WARNING, "Lost lock " + name + " (token " + token
                + "): its lease ran out or another instance took it.");
        }
    }

    @Override
    public String toString() {
        return "Lock[" + name + ", token " + token + (isHeld() ? "" : ", not held") + "]";
    }
}
