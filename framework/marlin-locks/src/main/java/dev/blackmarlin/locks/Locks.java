package dev.blackmarlin.locks;

import dev.blackmarlin.core.Lifecycle;
import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Locks across the app's instances, on the database it already has (ADR 0054):
 * <pre>{@code
 * // Run it here if no other instance is, or skip:
 * boolean ran = locks.tryRun("rebuild-search-index", Duration.ofMinutes(5), () -> search.rebuild());
 *
 * // Wait up to 10 s for the lock, then hold it:
 * try (Lock lock = locks.acquire("order:" + id, Duration.ofSeconds(30), Duration.ofSeconds(10))) {
 *     payments.charge(order, lock.token());
 * }
 * }</pre>
 * A held {@link Lock} is renewed at a third of its lease and released when closed. Each
 * acquisition is a new owner, so a lock this instance holds isn't taken again by the same
 * instance: a second {@code acquire} waits like any other.
 */
public final class Locks implements Lifecycle {

    private static final String INSTANCE = host() + "-" + UUID.randomUUID().toString().substring(0, 8);
    private static final long FIRST_WAIT_MS = 25;
    private static final long LONGEST_WAIT_MS = 500;

    private final LockStore store;
    private final ScheduledExecutorService renewals;
    private final Set<Lock> held = ConcurrentHashMap.newKeySet();

    private Locks(LockStore store) {
        this.store = Objects.requireNonNull(store, "store");
        this.renewals = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("marlin-locks").factory());
    }

    /**
     * Locks kept in {@code store}.
     *
     * @param store such as {@code new DatabaseLocks(db)}
     * @return the locks
     */
    public static Locks of(LockStore store) {
        return new Locks(store);
    }

    /**
     * Runs {@code work} while holding {@code name}, if no other instance holds it; otherwise
     * skips it.
     *
     * @param name  the lock
     * @param lease how long it's held without renewing; it's renewed while {@code work} runs
     * @param work  the work
     * @return true when it ran here
     */
    public boolean tryRun(String name, Duration lease, Runnable work) {
        Optional<Lock> lock = tryAcquire(name, lease);
        if (lock.isEmpty()) {
            return false;
        }
        try {
            work.run();
        } finally {
            lock.get().close();
        }
        return true;
    }

    /**
     * Takes {@code name} if it's free, without waiting.
     *
     * @param name  the lock
     * @param lease how long it's held without renewing
     * @return the lock, held; or empty when another instance holds it
     */
    public Optional<Lock> tryAcquire(String name, Duration lease) {
        check(name, lease);
        String owner = INSTANCE + "-" + UUID.randomUUID().toString().substring(0, 8);
        long started = System.nanoTime();
        long token = store.tryAcquire(name, owner, lease);
        if (token < 0) {
            return Optional.empty();
        }
        Lock lock = new Lock(this, name, owner, token, lease, started);
        held.add(lock);
        long every = Math.max(1, lease.toMillis() / 3);
        lock.renewing(renewals.scheduleAtFixedRate(() -> lock.renew(store), every, every, TimeUnit.MILLISECONDS));
        return Optional.of(lock);
    }

    /**
     * Takes {@code name}, waiting up to {@code wait} for another instance to release it.
     *
     * @param name  the lock
     * @param lease how long it's held without renewing
     * @param wait  how long to wait for it
     * @return the lock, held
     * @throws LockUnavailable when it's still held elsewhere after {@code wait}; 409 over HTTP
     */
    public Lock acquire(String name, Duration lease, Duration wait) {
        Objects.requireNonNull(wait, "wait");
        long deadline = System.nanoTime() + wait.toNanos();
        long pause = FIRST_WAIT_MS;
        while (true) {
            Optional<Lock> lock = tryAcquire(name, lease);
            if (lock.isPresent()) {
                return lock.get();
            }
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new LockUnavailable(name, wait);
            }
            try {
                Thread.sleep(Math.min(pause, TimeUnit.NANOSECONDS.toMillis(left) + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LockUnavailable(name, wait);
            }
            pause = Math.min(pause * 2, LONGEST_WAIT_MS);
        }
    }

    void release(Lock lock) {
        held.remove(lock);
        try {
            store.release(lock.name(), lock.owner(), lock.token());
        } catch (RuntimeException e) {
            System.getLogger(Locks.class.getName()).log(System.Logger.Level.WARNING, "Couldn't release lock " + lock.name()
                + "; it frees itself when its lease of " + lock.lease().toMillis() + " ms runs out: " + e.getMessage(), e);
        }
    }

    /** This instance's id, the start of every owner it writes, such as {@code web-1-3f2a9c01}. */
    public String instance() {
        return INSTANCE;
    }

    /**
     * Who holds {@code name} now, any instance, if the store can tell.
     *
     * @param name the lock
     * @return the holder, or empty when it's free
     */
    public Optional<LockHolder> holder(String name) {
        return store.holder(name);
    }

    /** The locks this instance holds now. */
    public List<Lock> held() {
        return List.copyOf(held);
    }

    /** The store, for the Dev UI. */
    public LockStore store() {
        return store;
    }

    /** Releases the locks still held, so other instances needn't wait for their leases. */
    @Override
    public void onStop() {
        for (Lock lock : Set.copyOf(held)) {
            lock.close();
        }
        renewals.shutdownNow();
    }

    private static void check(String name, Duration lease) {
        if (name == null || name.isBlank() || name.length() > 200) {
            throw new IllegalArgumentException("A lock name is 1 to 200 characters, such as \"rebuild-search-index\" or"
                + " \"order:\" + id.");
        }
        if (lease == null || lease.toMillis() < 100) {
            throw new IllegalArgumentException("Lock " + name + " needs a lease of at least 100 ms, longer than a pause the"
                + " work might take, such as Duration.ofSeconds(30).");
        }
    }

    private static String host() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "instance";
        }
    }
}
