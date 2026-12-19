package dev.blackmarlin.kafka;

import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's {@link Consumer} methods. Generated wiring adds them, one line per method:
 *
 * <pre>{@code
 * Consumers.of(c).consumer(OrderPlaced_Event.TYPE, "", (kafkaEvent, kafkaContext) -> billing.on(kafkaEvent),
 *     "Billing#on", 1, 3);
 * }</pre>
 */
public final class Consumers {

    /** Handles one event. */
    @FunctionalInterface
    public interface Handler<T> {
        void handle(T event, EventContext context) throws Exception;
    }

    /** One consumer method. {@code group} is empty for the app's group. */
    public record Definition<T>(EventType<T> type, String group, Handler<T> handler, String source, int concurrency,
                                int attempts) {
    }

    private final List<Definition<?>> consumers = new ArrayList<>();

    private Consumers() {
    }

    /** The app's consumers, created on first use. */
    public static Consumers of(Container container) {
        synchronized (container) {
            return container.find(Consumers.class).orElseGet(() -> {
                Consumers consumers = new Consumers();
                container.register(Consumers.class, consumers);
                return consumers;
            });
        }
    }

    public synchronized <T> void consumer(EventType<T> type, String group, Handler<T> handler, String source, int concurrency,
                                          int attempts) {
        consumers.add(new Definition<>(type, group, handler, source, concurrency, attempts));
    }

    public synchronized List<Definition<?>> list() {
        return List.copyOf(consumers);
    }
}
