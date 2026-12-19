package dev.blackmarlin.core.metrics;

import java.util.List;
import java.util.Map;

/**
 * One metric with all its series, as collected.
 *
 * @param name        dotted, such as {@code http.server.requests}
 * @param type        counter, gauge or timer
 * @param description what it measures
 * @param unit        {@code seconds}, {@code bytes}, or empty for a plain count
 * @param series      one per set of tag values
 */
public record MetricFamily(String name, Type type, String description, String unit, List<Series> series) {

    public MetricFamily {
        series = List.copyOf(series);
    }

    /** What kind of metric. */
    public enum Type {
        COUNTER,
        GAUGE,
        TIMER
    }

    /**
     * One set of tag values and its value.
     *
     * @param tags  the tag values, in the order registered
     * @param value the count or gauge value; for a timer, its count
     * @param timer a timer's buckets, or null
     */
    public record Series(Map<String, String> tags, double value, Timer.Snapshot timer) {
    }
}
