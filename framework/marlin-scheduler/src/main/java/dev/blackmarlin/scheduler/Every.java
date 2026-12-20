package dev.blackmarlin.scheduler;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a provider's method at an interval, or on the calendar: every few weeks, months or years
 * on given days.
 *
 * <pre>{@code
 * @Every("30s")                                                   // :00, :30 of every minute
 * @Every(value = "10d", at = "10:00")                             // every 10 days at 10:00
 * @Every(value = Repeat.WEEKLY, on = {"MON", "THU"}, at = "09:00")
 * @Every(value = "3 months", on = "last", at = "18:00")           // Jan, Apr, Jul, Oct
 * @Every(value = Repeat.MONTHLY, on = "first MON", at = {"09:00", "17:30"})
 * @Every(value = Repeat.YEARLY, on = "MAR 15")
 * }</pre>
 *
 * <p>Runs fall on multiples of the interval since the epoch, so every instance of the app agrees
 * on them: {@code @Every("5m")} runs at :00, :05, :10 and so on. Days, weeks (from Monday),
 * months and years are counted from 1970 in the zone, so {@code 3mo} runs in January, April, July
 * and October; {@code from} moves the cycle to start on a date.
 *
 * <p>Several {@code @Cron} and {@code @Every} on one method make one job that runs at each of
 * them.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
@Repeatable(Every.List.class)
public @interface Every {

    /**
     * The interval: {@code 500ms}, {@code 30s}, {@code 5m}, {@code 1h}, {@code 10d}, {@code 2w},
     * {@code 3mo}, {@code 1y}, words such as {@code "3 months"}, a {@link Repeat} constant,
     * ISO-8601, or {@code ${config.key:default}}. {@code -} turns it off.
     */
    String value();

    /**
     * Which days, for intervals in weeks, months or years: weekdays ({@code MON}), days of the
     * month ({@code 1}, {@code 15}, {@code last}, {@code first MON}, {@code last FRI}) or dates
     * ({@code MAR 15}). A day the month doesn't have runs on its last day. Empty means Monday, the
     * 1st, or 1 January.
     */
    String[] on() default {};

    /** Times of day, for intervals of a day or more: {@code 10:00}, {@code 22:30}, {@code 10am}, {@code 6:30pm}. Empty means 00:00 for calendar intervals. */
    String[] at() default {};

    /** The date the cycle starts on, such as {@code 2027-02-01}, for intervals of a day or more. Empty means counted from 1970. */
    String from() default "";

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
