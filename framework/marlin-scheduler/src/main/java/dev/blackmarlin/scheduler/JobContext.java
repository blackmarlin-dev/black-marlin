package dev.blackmarlin.scheduler;

import java.time.Instant;

/**
 * About the run in progress, for a job method that takes it as its one parameter.
 *
 * @param name        the job's name
 * @param scheduledAt when the run was due, the same on every instance; a key for work done once per run
 * @param manual      whether it was started by hand, from the Dev UI
 */
public record JobContext(String name, Instant scheduledAt, boolean manual) {
}
