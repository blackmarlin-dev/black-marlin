package dev.blackmarlin.scheduler;

import java.util.List;

/**
 * A scheduled job as the generated wiring registers it: its body and one or more schedules. With
 * several, it runs at each of them.
 *
 * @param name      its name in logs and the Dev UI
 * @param schedules when it runs
 * @param task      what it runs
 * @param source    where it's declared, such as {@code ReportsService#nightly}
 */
public record Job(String name, List<Schedule> schedules, Task task, String source) {

    public Job {
        schedules = List.copyOf(schedules);
    }

    /** A job's body: the annotated method. */
    @FunctionalInterface
    public interface Task {
        void run(JobContext context) throws Exception;
    }

    /**
     * One schedule as written.
     *
     * @param cron       true for a cron expression, false for an interval
     * @param expression the cron expression or interval, possibly a {@code ${config.key}}
     * @param at         for an interval in days, the time of day such as {@code 10:00}; else empty
     * @param zone       the time zone, or empty for {@code marlin.scheduler.zone}
     */
    public record Schedule(boolean cron, String expression, String at, String zone) {

        public static Schedule cron(String expression, String zone) {
            return new Schedule(true, expression, "", zone);
        }

        public static Schedule every(String interval, String at, String zone) {
            return new Schedule(false, interval, at, zone);
        }
    }
}
