package dev.blackmarlin.notifications;

import dev.blackmarlin.queue.PermanentFailure;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.Queues;
import java.time.Instant;
import java.util.UUID;

/**
 * The notifications' side of marlin-queue: one job per notification and channel, added in the
 * caller's transaction, so a rolled-back order sends nothing. Kept apart from
 * {@link Notifications} so apps without marlin-queue never load it.
 */
final class NotificationQueue {

    /** One notification to send on one channel. */
    record Job(UUID notification, Channel channel) {
    }

    static final int ATTEMPTS = 5;
    static final String BACKOFF = "exponential 30s";

    private final Queue<Job> queue;

    NotificationQueue(Object queues, String name, Notifications notifications) {
        Queues q = (Queues) queues;
        this.queue = q.of(name, Job.class);
        q.worker(name, Job.class, (job, context) -> {
            try {
                notifications.deliver(job.notification(), job.channel());
            } catch (NotificationChannel.Failed e) {
                if (!e.retryable()) {
                    throw new PermanentFailure(e.getMessage(), e);
                }
                throw e;
            }
        }, "marlin-notifications (Notifications)", 4);
    }

    void add(UUID notification, Channel channel, Instant at) {
        Queue.Add<Job> job = queue.job(new Job(notification, channel)).attempts(ATTEMPTS).backoff(BACKOFF)
            .id(notification + ":" + channel + (at == null ? "" : ":" + at.toEpochMilli()));
        if (at != null) {
            job.at(at);
        }
        job.add();
    }
}
