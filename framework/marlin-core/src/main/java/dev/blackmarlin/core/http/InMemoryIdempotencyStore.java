package dev.blackmarlin.core.http;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps idempotent responses in this process's memory until they expire. Right for a single
 * instance and for tests; responses are lost on restart and aren't shared between instances.
 */
public final class InMemoryIdempotencyStore implements IdempotencyStore {

    private static final int SWEEP_EVERY = 256;

    /** {@code response} is {@code null} while the first request is still running. */
    private record Entry(String fingerprint, StoredResponse response, long expiresAt) {
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicInteger claims = new AtomicInteger();
    private final Clock clock;

    public InMemoryIdempotencyStore() {
        this(Clock.systemUTC());
    }

    /**
     * A store with its own clock, for tests of expiry.
     *
     * @param clock the time source
     */
    public InMemoryIdempotencyStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Claim claim(String key, String fingerprint, Duration ttl) {
        long now = clock.millis();
        if (claims.incrementAndGet() % SWEEP_EVERY == 0) {
            entries.values().removeIf(e -> e.expiresAt() <= now);
        }
        Claim[] outcome = new Claim[1];
        entries.compute(key, (k, existing) -> {
            if (existing == null || existing.expiresAt() <= now) {
                outcome[0] = new Claimed();
                return new Entry(fingerprint, null, now + ttl.toMillis());
            }
            if (!existing.fingerprint().equals(fingerprint)) {
                outcome[0] = new Mismatch();
            } else if (existing.response() == null) {
                outcome[0] = new InProgress();
            } else {
                outcome[0] = new Completed(existing.response());
            }
            return existing;
        });
        return outcome[0];
    }

    @Override
    public void complete(String key, StoredResponse response, Duration ttl) {
        long expiresAt = clock.millis() + ttl.toMillis();
        entries.computeIfPresent(key, (k, e) -> new Entry(e.fingerprint(), response, expiresAt));
    }

    @Override
    public void release(String key) {
        entries.remove(key);
    }

    /**
     * How many keys are held, including expired ones not yet swept.
     *
     * @return the number of entries
     */
    public int size() {
        return entries.size();
    }
}
