package dev.blackmarlin.core.metrics;

import java.util.concurrent.atomic.LongAdder;

/** A count that only goes up, such as requests served or emails sent. */
public final class Counter {

    private final LongAdder count = new LongAdder();

    Counter() {
    }

    /** Adds one. */
    public void increment() {
        count.increment();
    }

    /**
     * Adds {@code amount}.
     *
     * @param amount zero or more
     */
    public void add(long amount) {
        if (amount < 0) {
            throw new IllegalArgumentException("A counter only goes up; use a gauge for a value that can fall.");
        }
        count.add(amount);
    }

    /** The count so far. */
    public long count() {
        return count.sum();
    }
}
