package dev.blackmarlin.locks;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Locks in this JVM, for tests and apps that run one instance. They don't stop another instance
 * of the app, so use a database or Redis store when there's more than one.
 */
public final class MemoryLocks implements LockStore {

    private record Held(String owner, Instant until, long token) {
    }

    private final Clock clock;
    private final Map<String, Held> locks = new HashMap<>();

    public MemoryLocks() {
        this(Clock.systemUTC());
    }

    /** With a clock of your own, to test leases without waiting. */
    public MemoryLocks(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized long tryAcquire(String name, String owner, Duration lease) {
        Instant now = clock.instant();
        Held held = locks.get(name);
        if (held != null && held.owner() != null && held.until().isAfter(now)) {
            return -1;
        }
        long token = held == null ? 1 : held.token() + 1;
        locks.put(name, new Held(owner, now.plus(lease), token));
        return token;
    }

    @Override
    public synchronized boolean renew(String name, String owner, long token, Duration lease) {
        Held held = locks.get(name);
        if (held == null || !owner.equals(held.owner()) || held.token() != token) {
            return false;
        }
        locks.put(name, new Held(owner, clock.instant().plus(lease), token));
        return true;
    }

    @Override
    public synchronized Optional<LockHolder> holder(String name) {
        Held held = locks.get(name);
        Instant now = clock.instant();
        if (held == null || held.owner() == null || !held.until().isAfter(now)) {
            return Optional.empty();
        }
        return Optional.of(new LockHolder(held.owner(), held.token(), Duration.between(now, held.until()).toMillis()));
    }

    @Override
    public synchronized void release(String name, String owner, long token) {
        Held held = locks.get(name);
        if (held != null && owner.equals(held.owner()) && held.token() == token) {
            locks.put(name, new Held(null, clock.instant(), token));
        }
    }
}
