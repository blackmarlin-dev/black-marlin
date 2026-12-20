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
     * @param on         for intervals in weeks, months or years, the days; else empty
     * @param at         for intervals of a day or more, the times of day such as {@code 10:00}; else empty
     * @param from       the date the cycle starts on, such as {@code 2027-02-01}, or empty
     * @param zone       the time zone, or empty for {@code marlin.scheduler.zone}
     */
    public record Schedule(boolean cron, String expression, List<String> on, List<String> at, String from, String zone) {

        public Schedule {
            on = List.copyOf(on);
            at = List.copyOf(at);
        }

        public static Schedule cron(String expression, String zone) {
            return new Schedule(true, expression, List.of(), List.of(), "", zone);
        }

        public static Schedule every(String interval, String at, String zone) {
            return new Schedule(false, interval, List.of(), at.isEmpty() ? List.of() : List.of(at), "", zone);
        }

        public static Schedule every(String interval, List<String> on, List<String> at, String from, String zone) {
            return new Schedule(false, interval, on, at, from, zone);
        }
    }
}
