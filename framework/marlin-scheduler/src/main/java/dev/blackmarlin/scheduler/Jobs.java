package dev.blackmarlin.scheduler;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's {@code @Cron} and {@code @Every} jobs. Generated wiring adds them, one chain per
 * method; the scheduler runs them once the app has started.
 *
 * <pre>{@code
 * Jobs.of(c).job("Catalogue.sync", jobContext -> catalogue.sync(), "Catalogue#sync")
 *     .every("10d", "10:00", "")
 *     .cron("0 0 18 * * FRI", "");
 * }</pre>
 */
public final class Jobs {

    private final List<Builder> jobs = new ArrayList<>();

    private Jobs() {
    }

    /** The app's jobs, created on first use. */
    public static Jobs of(Container container) {
        synchronized (container) {
            return container.find(Jobs.class).orElseGet(() -> {
                Jobs jobs = new Jobs();
                container.register(Jobs.class, jobs);
                return jobs;
            });
        }
    }

    /** Starts a job; add its schedules to what this returns. */
    public synchronized Builder job(String name, Job.Task task, String source) {
        for (Builder existing : jobs) {
            if (existing.name.equals(name)) {
                throw new IllegalStateException("Two jobs are named " + name + ": " + existing.source + " and " + source
                    + ". Give one another name with name = \"...\".");
            }
        }
        Builder job = new Builder(name, task, source);
        jobs.add(job);
        return job;
    }

    public synchronized List<Job> list() {
        return jobs.stream().map(b -> new Job(b.name, b.schedules, b.task, b.source)).toList();
    }

    /** One job's schedules. It runs at each of them. */
    public static final class Builder {
        private final String name;
        private final Job.Task task;
        private final String source;
        private final List<Job.Schedule> schedules = new ArrayList<>();

        private Builder(String name, Job.Task task, String source) {
            this.name = name;
            this.task = task;
            this.source = source;
        }

        /** Also runs on a cron schedule; {@code zone} empty for {@code marlin.scheduler.zone}. */
        public synchronized Builder cron(String expression, String zone) {
            schedules.add(Job.Schedule.cron(expression, zone));
            return this;
        }

        /** Also runs at an interval; {@code at} is a time of day for intervals in days, else empty. */
        public synchronized Builder every(String interval, String at, String zone) {
            schedules.add(Job.Schedule.every(interval, at, zone));
            return this;
        }
    }
}
