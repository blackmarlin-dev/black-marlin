package dev.blackmarlin.kafka;

import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.core.inject.Container;
import java.util.ArrayList;
import java.util.List;

/**
 * The app's {@link Consumer} methods. Generated wiring adds them, one line per method:
 *
 * <pre>{@code
 * Consumers.of(c).consumer(OrderPlaced_Event.TYPE, "", (kafkaEvent, kafkaContext) -> billing.on(kafkaEvent),
 *     "Billing#on", 1, 3);
 * Consumers.of(c).consumer(OrderPlaced_Event.TYPE, "", (kafkaEvent, kafkaContext) -> audit.on(kafkaEvent),
 *     "Audit#on", 1, 3, List.of(timing));
 * }</pre>
 */
public final class Consumers {

    /** Handles one event. */
    @FunctionalInterface
    public interface Handler<T> {
        void handle(T event, EventContext context) throws Exception;
    }

    /**
     * One consumer method. {@code group} is empty for the app's group. {@code interceptors} run
     * around the method, outermost first: the app's event interceptors (added when the app
     * starts), then the class's and the method's {@code @UseInterceptors}.
     */
    public record Definition<T>(EventType<T> type, String group, Handler<T> handler, String source, int concurrency,
                                int attempts, List<Interceptor> interceptors) {

        public Definition {
            interceptors = interceptors == null ? List.of() : List.copyOf(interceptors);
        }

        /** A consumer without interceptors. */
        public Definition(EventType<T> type, String group, Handler<T> handler, String source, int concurrency, int attempts) {
            this(type, group, handler, source, concurrency, attempts, List.of());
        }

        /** This consumer with these interceptors, outermost first. */
        public Definition<T> withInterceptors(List<Interceptor> interceptors) {
            return new Definition<>(type, group, handler, source, concurrency, attempts, interceptors);
        }

        /**
         * Hands one event to the method, through the interceptors. An interceptor that doesn't
         * call {@code proceed()} skips the event: the method doesn't run, and the event counts as
         * handled.
         */
        void handle(T event, EventContext context) throws Exception {
            if (interceptors.isEmpty()) {
                handler.handle(event, context);
            } else {
                intercept(event, context, 0);
            }
        }

        private Object intercept(T event, EventContext context, int index) throws Exception {
            if (index == interceptors.size()) {
                handler.handle(event, context);
                return null;
            }
            // What an interceptor returns is ignored: a consumer method returns nothing to replace.
            interceptors.get(index).intercept(Invocation.of(Invocation.Type.EVENT, null, source, context, event,
                () -> intercept(event, context, index + 1)));
            return null;
        }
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

    /** A consumer with the interceptors of its class and method's {@code @UseInterceptors}. */
    public synchronized <T> void consumer(EventType<T> type, String group, Handler<T> handler, String source, int concurrency,
                                          int attempts, List<Interceptor> interceptors) {
        consumers.add(new Definition<>(type, group, handler, source, concurrency, attempts, interceptors));
    }

    public synchronized List<Definition<?>> list() {
        return List.copyOf(consumers);
    }
}
