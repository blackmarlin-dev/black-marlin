package dev.blackmarlin.firebase;

import dev.blackmarlin.queue.PermanentFailure;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.Queues;
import java.time.Duration;

/**
 * {@link Push}'s use of marlin-queue, in a class of its own: marlin-queue is optional, and only
 * this class names its types, so apps without it load {@code Push} fine.
 */
final class PushQueue {

    private final Queue<Push.PushJob> queue;

    PushQueue(Object queues, Push push) {
        Queues q = (Queues) queues;
        q.worker(Push.QUEUE, Push.PushJob.class, (job, attempt) -> push.work(job), "marlin-firebase (Push)", 4);
        this.queue = q.of(Push.QUEUE, Push.PushJob.class);
    }

    String add(Push.PushJob job) {
        return queue.add(job);
    }

    void later(Push.PushJob job, Duration wait) {
        queue.job(job).delay(wait).add();
    }

    /** Fails the job without retries, so it shows in the queue's failed list. */
    static RuntimeException refused(String message) {
        return new PermanentFailure(message);
    }
}
