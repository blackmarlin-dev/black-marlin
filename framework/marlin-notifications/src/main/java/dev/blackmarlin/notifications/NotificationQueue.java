package dev.blackmarlin.notifications;

import dev.blackmarlin.queue.PermanentFailure;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.Queues;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * The notifications' side of marlin-queue: one job per notification and channel, added in the
 * caller's transaction, so a rolled-back order sends nothing, and one job per digest. Kept apart
 * from {@link Notifications} so apps without marlin-queue never load it.
 */
final class NotificationQueue {

    /**
     * One notification to send on one channel, or, with no notification, the account's digest on
     * that channel.
     */
    record Job(UUID notification, String account, Channel channel, int attempt) {
    }

    static final int ATTEMPTS = 5;
    static final String BACKOFF = "exponential 30s";

    private final Queue<Job> queue;
    private final Notifications notifications;

    NotificationQueue(Object queues, String name, Notifications notifications) {
        Queues q = (Queues) queues;
        this.notifications = notifications;
        this.queue = q.of(name, Job.class);
        q.worker(name, Job.class, (job, context) -> run(job), "marlin-notifications (Notifications)", 4);
    }

    private void run(Job job) {
        try {
            if (job.notification() == null) {
                notifications.sendDigest(job.account(), job.channel());
            } else {
                notifications.deliver(job.notification(), job.channel());
            }
        } catch (NotificationChannel.Failed e) {
            if (!e.retryable()) {
                throw new PermanentFailure(e.getMessage(), e);
            }
            if (e.retryAfter() != null && job.attempt() < ATTEMPTS) {
                // The provider said when: a job at that time instead of the queue's backoff.
                Instant at = notifications.now().plus(e.retryAfter().compareTo(Duration.ofHours(1)) > 0
                    ? Duration.ofHours(1) : e.retryAfter());
                add(new Job(job.notification(), job.account(), job.channel(), job.attempt() + 1), at);
                return;
            }
            throw e;
        }
    }

    /** Sends {@code notification} on {@code channel}, at {@code at} or now. */
    void add(UUID notification, Channel channel, Instant at) {
        add(new Job(notification, null, channel, 1), at);
    }

    /** Sends the account's digest on {@code channel} at {@code at}; one job per account, channel and time. */
    void digest(String account, Channel channel, Instant at) {
        add(new Job(null, account, channel, 1), at);
    }

    private void add(Job job, Instant at) {
        String id = (job.notification() != null ? job.notification().toString() : "digest:" + job.account()) + ":" + job.channel()
            + (at == null ? "" : ":" + at.toEpochMilli()) + (job.attempt() > 1 ? ":" + job.attempt() : "");
        Queue.Add<Job> add = queue.job(job).attempts(job.attempt() > 1 ? ATTEMPTS - job.attempt() + 1 : ATTEMPTS).backoff(BACKOFF)
            .id(id);
        if (at != null) {
            add.at(at);
        }
        add.add();
    }
}
