package dev.blackmarlin.core.metrics;

/**
 * A provided object with metrics of its own, such as a {@code Db} with its pool. The app calls
 * {@link #registerMetrics} once at startup for each provider that implements it.
 */
@FunctionalInterface
public interface MetricsSource {

    /**
     * Registers this object's counters, gauges and timers.
     *
     * @param metrics the app's metrics
     */
    void registerMetrics(Metrics metrics);
}
