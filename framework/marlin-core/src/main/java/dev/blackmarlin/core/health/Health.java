package dev.blackmarlin.core.health;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The result of one {@link HealthCheck}: up or down, with optional details such as a pool's size.
 * Details appear in {@code /health} responses only when {@code marlin.health.details} is true
 * (the default in the dev and test profiles), since they can reveal internals.
 *
 * <pre>{@code
 * return Health.up().with("queued", queue.size());
 * return Health.down("broker unreachable");
 * }</pre>
 *
 * @param status  up or down
 * @param details extra values to show, in order
 */
public record Health(Status status, Map<String, Object> details) {

    /** Whether a check passed. */
    public enum Status {
        UP,
        DOWN
    }

    public Health {
        if (status == null) {
            throw new IllegalArgumentException("status is required: use Health.up() or Health.down(reason)");
        }
        details = Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    /**
     * A passing result.
     *
     * @return an up result without details
     */
    public static Health up() {
        return new Health(Status.UP, Map.of());
    }

    /**
     * A failing result.
     *
     * @param reason why, shown as the {@code reason} detail
     * @return a down result
     */
    public static Health down(String reason) {
        return new Health(Status.DOWN, reason == null ? Map.of() : Map.of("reason", reason));
    }

    /**
     * This result with one more detail.
     *
     * @param key   the detail's name
     * @param value its value, written as JSON
     * @return a new result
     */
    public Health with(String key, Object value) {
        Map<String, Object> next = new LinkedHashMap<>(details);
        next.put(key, value);
        return new Health(status, next);
    }

    /**
     * Whether the check passed.
     *
     * @return true when up
     */
    public boolean isUp() {
        return status == Status.UP;
    }
}
