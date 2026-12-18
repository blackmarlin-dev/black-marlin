package dev.blackmarlin.scheduler;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a provider's method at a fixed interval.
 *
 * <pre>{@code
 * @Every("30s")                              // :00, :30 of every minute
 * public void poll() { ... }
 *
 * @Every(value = "10d", at = "10:00")        // every 10 days, at 10:00
 * @Cron("0 0 18 * * FRI")                    // and every Friday at 18:00
 * public void syncCatalogue() { ... }
 * }</pre>
 *
 * <p>Runs fall on multiples of the interval since the epoch, so every instance of the app agrees
 * on them: {@code @Every("5m")} runs at :00, :05, :10 and so on. With {@code at}, the interval is
 * in whole days, counted from 1 January 1970 in the zone, and the job runs at that time of day.
 *
 * <p>Several {@code @Cron} and {@code @Every} on one method make one job that runs at each of
 * them.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
@Repeatable(Every.List.class)
public @interface Every {

    /** The interval: {@code 500ms}, {@code 30s}, {@code 5m}, {@code 1h}, {@code 10d}, ISO-8601, or {@code ${config.key:default}}. {@code -} turns it off. */
    String value();

    /** The time of day for an interval in days: {@code 10:00}, {@code 22:30}, {@code 10am}, {@code 6:30pm}. */
    String at() default "";

    /** The time zone of {@code at}, such as {@code Europe/Paris}. Empty means {@code marlin.scheduler.zone}, else UTC. */
    String zone() default "";

    /** The job's name in logs and the Dev UI. Empty means {@code Class.method}; with several schedules, set it on one. */
    String name() default "";

    /** Holds repeated {@code @Every}s; Java writes it for you. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    @interface List {
        Every[] value();
    }
}
