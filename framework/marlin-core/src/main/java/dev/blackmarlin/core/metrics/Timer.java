package dev.blackmarlin.core.metrics;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;

/**
 * How long something took, such as a request or a query: a count, a sum and a fixed set of
 * buckets from 1 ms to 60 s, from which percentiles are estimated.
 */
public final class Timer {

    /** The buckets' upper bounds, in seconds; one more bucket counts everything slower. */
    public static final double[] BOUNDS = {0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60};

    private static final long[] BOUND_NANOS = Arrays.stream(BOUNDS).mapToLong(s -> Math.round(s * 1e9)).toArray();

    private final LongAdder[] buckets = new LongAdder[BOUNDS.length + 1];
    private final LongAdder sumNanos = new LongAdder();

    Timer() {
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new LongAdder();
        }
    }

    /**
     * Records one event.
     *
     * @param time how long it took
     */
    public void record(Duration time) {
        recordNanos(time.toNanos());
    }

    /**
     * Records one event.
     *
     * @param nanos how long it took, in nanoseconds
     */
    public void recordNanos(long nanos) {
        long n = Math.max(0, nanos);
        int i = 0;
        while (i < BOUND_NANOS.length && n > BOUND_NANOS[i]) {
            i++;
        }
        buckets[i].increment();
        sumNanos.add(n);
    }

    /** The counts so far. */
    public Snapshot snapshot() {
        long[] counts = new long[buckets.length];
        long total = 0;
        for (int i = 0; i < buckets.length; i++) {
            counts[i] = buckets[i].sum();
            total += counts[i];
        }
        return new Snapshot(total, sumNanos.sum() / 1e9, counts);
    }

    /**
     * A timer's counts at one moment.
     *
     * @param count      events recorded
     * @param sumSeconds their total time
     * @param buckets    events per bucket (not cumulative); the last counts those over 60 s
     */
    public record Snapshot(long count, double sumSeconds, long[] buckets) {

        public Snapshot {
            buckets = buckets.clone();
        }

        @Override
        public long[] buckets() {
            return buckets.clone();
        }

        /**
         * What happened since {@code earlier}, for rates and percentiles over a window.
         *
         * @param earlier a snapshot of the same timer taken before this one
         * @return the difference
         */
        public Snapshot minus(Snapshot earlier) {
            long[] diff = new long[buckets.length];
            for (int i = 0; i < diff.length; i++) {
                diff[i] = Math.max(0, buckets[i] - earlier.buckets[i]);
            }
            return new Snapshot(Math.max(0, count - earlier.count), Math.max(0, sumSeconds - earlier.sumSeconds), diff);
        }

        /** A snapshot with no events. */
        public static Snapshot empty() {
            return new Snapshot(0, 0, new long[BOUNDS.length + 1]);
        }

        /**
         * This snapshot and {@code other} together, such as every route's requests as one.
         *
         * @param other a snapshot of a timer with the same buckets
         * @return the sum
         */
        public Snapshot plus(Snapshot other) {
            long[] sum = new long[buckets.length];
            for (int i = 0; i < sum.length; i++) {
                sum[i] = buckets[i] + other.buckets[i];
            }
            return new Snapshot(count + other.count, sumSeconds + other.sumSeconds, sum);
        }

        /** The mean time in seconds, or 0 with no events. */
        public double meanSeconds() {
            return count == 0 ? 0 : sumSeconds / count;
        }

        /**
         * Estimates a percentile by interpolating inside its bucket.
         *
         * @param q between 0 and 1, such as 0.95
         * @return seconds, or 0 with no events; events over 60 s count as 60 s
         */
        public double percentile(double q) {
            if (count == 0) {
                return 0;
            }
            double rank = Math.min(1, Math.max(0, q)) * count;
            long seen = 0;
            for (int i = 0; i < buckets.length; i++) {
                if (buckets[i] == 0) {
                    continue;
                }
                if (seen + buckets[i] >= rank) {
                    if (i == BOUNDS.length) {
                        return BOUNDS[BOUNDS.length - 1];
                    }
                    double low = i == 0 ? 0 : BOUNDS[i - 1];
                    return low + (BOUNDS[i] - low) * ((rank - seen) / buckets[i]);
                }
                seen += buckets[i];
            }
            return BOUNDS[BOUNDS.length - 1];
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Snapshot s && s.count == count && s.sumSeconds == sumSeconds && Arrays.equals(s.buckets, buckets);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(count) * 31 + Arrays.hashCode(buckets);
        }

        @Override
        public String toString() {
            return "Snapshot[count=" + count + ", sumSeconds=" + sumSeconds + ", buckets=" + Arrays.toString(buckets) + "]";
        }
    }
}
