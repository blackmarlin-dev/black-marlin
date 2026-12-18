package dev.blackmarlin.core.http;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Counts {@code @RateLimit} requests in this process's memory. Right for a single instance and
 * for tests; with several instances each one counts separately, so callers get the limit once
 * per instance.
 */
public final class InMemoryRateLimitStore implements RateLimitStore {

    private static final int SWEEP_EVERY = 1024;

    private record Bucket(long window, long current, long previous, long expiresAt) {
    }

    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicInteger hits = new AtomicInteger();
    private final Clock clock;

    public InMemoryRateLimitStore() {
        this(Clock.systemUTC());
    }

    /**
     * A store with its own clock, for tests.
     *
     * @param clock the time source
     */
    public InMemoryRateLimitStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public Counts hit(String key, Duration window) {
        long now = clock.millis();
        long length = window.toMillis();
        long index = Math.floorDiv(now, length);
        if (hits.incrementAndGet() % SWEEP_EVERY == 0) {
            buckets.values().removeIf(b -> b.expiresAt() <= now);
        }
        Bucket bucket = buckets.compute(key, (k, old) -> {
            long expiresAt = (index + 2) * length;
            if (old == null || old.window() < index - 1) {
                return new Bucket(index, 1, 0, expiresAt);
            }
            if (old.window() == index - 1) {
                return new Bucket(index, 1, old.current(), expiresAt);
            }
            return new Bucket(old.window(), old.current() + 1, old.previous(), expiresAt);
        });
        return new Counts(bucket.current(), bucket.previous(), Duration.ofMillis(now - index * length));
    }

    /** How many keys are counted now, for tests of the sweep. */
    int size() {
        return buckets.size();
    }
}
