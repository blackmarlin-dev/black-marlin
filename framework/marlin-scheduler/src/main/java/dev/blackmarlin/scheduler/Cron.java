package dev.blackmarlin.scheduler;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs a provider's method on a cron schedule. The build registers it; nothing else is needed.
 *
 * <pre>{@code
 * @Cron("0 0 3 * * *")                        // 03:00 every day
 * public void purgeExpiredSessions() { ... }
 *
 * @Cron(value = "0 30 8 * * MON-FRI", zone = "Europe/Paris")
 * public void sendDigest(JobContext job) { ... }
 *
 * @Cron("${reports.cron:0 0 6 * * *}")        // from config; "-" turns it off
 * public void buildReports() { ... }
 * }</pre>
 *
 * <p>Six fields, {@code second minute hour day-of-month month day-of-week}, or the five of Unix
 * cron without seconds. Fields take {@code *}, numbers, ranges ({@code 1-5}), lists ({@code 1,15}),
 * steps ({@code *}{@code /15}, {@code 10-50/10}), names ({@code JAN}, {@code MON}) and {@code ?}
 * for "any". {@code L} as the day of month is the last day. When both day fields are restricted,
 * either may match, as in Unix cron. Macros: {@code @hourly}, {@code @daily}, {@code @weekly},
 * {@code @monthly}, {@code @yearly}.
 *
 * <p>Several {@code @Cron} and {@code @Every} on one method make one job that runs at each of
 * them.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
@Repeatable(Cron.List.class)
public @interface Cron {

    /** The cron expression, or {@code ${config.key:default}}. {@code -} turns the job off. */
    String value();

    /** The time zone, such as {@code Europe/Paris}. Empty means {@code marlin.scheduler.zone}, else UTC. */
    String zone() default "";

    /** The job's name in logs and the Dev UI. Empty means {@code Class.method}; with several schedules, set it on one. */
    String name() default "";

    /** Holds repeated {@code @Cron}s; Java writes it for you. */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.METHOD)
    @interface List {
        Cron[] value();
    }
}
