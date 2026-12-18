package dev.blackmarlin.mail;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.queue.PermanentFailure;
import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.Queues;
import java.util.function.Consumer;

/**
 * The mailer's side of marlin-queue: adds rendered emails to the mail queue and works on it. Kept
 * apart from {@link Mailer} so apps without marlin-queue never load it.
 */
final class MailQueue {

    static final int ATTEMPTS = 5;
    static final String BACKOFF = "exponential 30s";
    static final int CONCURRENCY = 2;

    private final Queue<MailMessage> queue;
    private final boolean configuredAttempts;
    private final boolean configuredBackoff;

    MailQueue(Queues queues, String name, Config config, Mailer mailer) {
        this.queue = queues.of(name, MailMessage.class);
        this.configuredAttempts = config != null && config.get("marlin.queues." + name + ".attempts").isPresent();
        this.configuredBackoff = config != null && config.get("marlin.queues." + name + ".backoff").isPresent();
        queues.worker(name, MailMessage.class, (message, job) -> {
            try {
                mailer.deliver(message);
            } catch (MailException e) {
                if (e.permanent()) {
                    throw new PermanentFailure(e.getMessage(), e);
                }
                throw e;
            }
        }, "marlin-mail (Mailer)", CONCURRENCY);
    }

    String name() {
        return queue.name();
    }

    String add(MailMessage message, Consumer<Queue.Add<MailMessage>> options) {
        Queue.Add<MailMessage> job = queue.job(message).id(message.id());
        if (!configuredAttempts) {
            job.attempts(ATTEMPTS);
        }
        if (!configuredBackoff) {
            job.backoff(BACKOFF);
        }
        if (options != null) {
            options.accept(job);
        }
        return job.add();
    }
}
