package dev.blackmarlin.queue;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Where a queue's jobs are kept: {@link InMemoryQueueStore}, {@link DatabaseQueueStore} (Postgres)
 * or {@link RedisQueueStore}. Every method is safe to call from many threads and instances at once;
 * a job is claimed by one worker at a time, which then holds it until {@code lockedUntil}.
 *
 * <p>A job is waiting, delayed (waiting for a later time), active, completed or failed. Jobs are
 * identified by queue and id.
 */
public interface QueueStore {

    /** Where a job is in its life. */
    enum State {
        WAITING, DELAYED, ACTIVE, COMPLETED, FAILED;

        /** The lower-case name used in JSON and URLs. */
        public String key() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * A job to add.
     *
     * @param trace the trace it was added in, as {@code traceparent}, then a space and the
     *              {@code tracestate} when there is one (ADR 0076); {@code null} outside a trace
     */
    record NewJob(String queue, String id, String payload, int priority, int maxAttempts, String backoff,
                  Instant runAt, Instant addedAt, String trace) {

        public NewJob(String queue, String id, String payload, int priority, int maxAttempts, String backoff,
                      Instant runAt, Instant addedAt) {
            this(queue, id, payload, priority, maxAttempts, backoff, runAt, addedAt, null);
        }
    }

    /**
     * A job a worker has claimed; {@code attempt} counts this one.
     *
     * @param trace the trace it was added in, as {@link NewJob#trace()} stores it; {@code null} when
     *              it was added outside one or the store doesn't keep it
     */
    record Claimed(String queue, String id, String payload, int attempt, int maxAttempts, String backoff, Instant addedAt,
                   String trace) {

        public Claimed(String queue, String id, String payload, int attempt, int maxAttempts, String backoff, Instant addedAt) {
            this(queue, id, payload, attempt, maxAttempts, backoff, addedAt, null);
        }
    }

    /** A job as the Dev UI shows it. */
    record View(String id, State state, String payload, int priority, int attempts, int maxAttempts, Instant addedAt,
                Instant runAt, Instant finishedAt, String error) {
    }

    /**
     * Adds a job. When the queue already has a job with this id, in any state, that one is kept
     * and this returns false.
     */
    boolean add(NewJob job);

    /** Takes the next due job, highest priority first, then oldest; empty when none is due. */
    Optional<Claimed> claim(String queue, Instant now, Instant lockedUntil, String owner);

    /** Keeps holding running jobs: their leases now end at {@code lockedUntil}. */
    void extend(String queue, Collection<String> ids, Instant lockedUntil, String owner);

    /** Marks a job done. False when {@code owner} no longer holds it (its lease ran out). */
    boolean complete(String queue, String id, String owner, Instant now);

    /** Puts a job back to run again at {@code runAt}, keeping its attempts. False when {@code owner} doesn't hold it. */
    boolean release(String queue, String id, String owner, Instant runAt, Instant now, String error);

    /** Marks a job failed for good. False when {@code owner} doesn't hold it. */
    boolean fail(String queue, String id, String owner, Instant now, String error);

    /**
     * Jobs whose lease ran out, because the instance running them stopped: back to waiting, or
     * failed when they have no attempts left.
     *
     * @return how many jobs were taken back
     */
    int reclaim(String queue, Instant now, String error);

    /** Deletes the oldest completed and failed jobs beyond the numbers to keep. */
    void trim(String queue, int keepCompleted, int keepFailed);

    /** How many jobs are in each state. */
    Map<State, Long> counts(String queue, Instant now);

    /** Up to {@code limit} jobs in {@code state}: next first for waiting ones, newest first for finished ones. */
    List<View> list(String queue, State state, int limit, Instant now);

    /** A failed job back to waiting, with its attempts reset. False when there's no such failed job. */
    boolean requeue(String queue, String id, Instant now);

    /** Deletes a job in any state. False when there's no such job. */
    boolean remove(String queue, String id);

    /**
     * Whether {@link #add} joins the caller's database transaction, so a job added in a
     * transaction exists only if it commits. Other stores get the job after the commit.
     */
    default boolean transactional() {
        return false;
    }
}
