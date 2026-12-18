package dev.blackmarlin.queue;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's {@link Worker} methods. Generated wiring adds them, one line per method:
 *
 * <pre>{@code
 * Workers.of(c).worker("emails", WelcomeEmail.class, (queuePayload, queueJob) -> mailer.send(queuePayload),
 *     "Mailer#send", 1);
 * }</pre>
 */
public final class Workers {

    /** Runs one job. */
    @FunctionalInterface
    public interface Handler<T> {
        void handle(T payload, QueueJob job) throws Exception;
    }

    /** One worker method. */
    public record Definition<T>(String queue, Class<T> type, Handler<T> handler, String source, int concurrency) {
    }

    private final List<Definition<?>> workers = new ArrayList<>();

    private Workers() {
    }

    /** The app's workers, created on first use. */
    public static Workers of(Container container) {
        synchronized (container) {
            return container.find(Workers.class).orElseGet(() -> {
                Workers workers = new Workers();
                container.register(Workers.class, workers);
                return workers;
            });
        }
    }

    public synchronized <T> void worker(String queue, Class<T> type, Handler<T> handler, String source, int concurrency) {
        for (Definition<?> existing : workers) {
            if (existing.queue().equals(queue)) {
                throw new IllegalStateException("Queue " + queue + " has two workers: " + existing.source() + " and " + source
                    + ". A queue has one worker method; use another queue for the other.");
            }
        }
        workers.add(new Definition<>(queue, type, handler, source, concurrency));
    }

    public synchronized List<Definition<?>> list() {
        return List.copyOf(workers);
    }
}
