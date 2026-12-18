package dev.blackmarlin.queue;

import java.time.Instant;

/**
 * The job a {@link Worker} method is running, for methods that take it as their second parameter.
 *
 * @param queue       the queue's name
 * @param id          the job's id
 * @param attempt     this attempt, from 1
 * @param maxAttempts how many attempts the job gets
 * @param addedAt     when the job was added
 */
public record QueueJob(String queue, String id, int attempt, int maxAttempts, Instant addedAt) {

    /** Whether a failure now fails the job for good. */
    public boolean lastAttempt() {
        return attempt >= maxAttempts;
    }
}
