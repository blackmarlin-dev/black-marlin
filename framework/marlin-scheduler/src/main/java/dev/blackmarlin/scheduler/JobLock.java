package dev.blackmarlin.scheduler;

import java.time.Duration;
import java.time.Instant;

/**
 * Makes each run of a job happen on one instance when the app runs on several. Provide one in a
 * module: {@link RedisJobLock} or {@link DatabaseJobLock}. Without one, every instance runs every
 * job.
 */
public interface JobLock {

    /**
     * Claims the run of {@code job} due at {@code tick} for this instance.
     *
     * @param hold how long the claim must last at least
     * @return true when this instance should run it, false when another has
     */
    boolean claim(String job, Instant tick, Duration hold);
}
