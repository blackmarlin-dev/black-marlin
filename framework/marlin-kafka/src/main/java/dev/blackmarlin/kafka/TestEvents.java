package dev.blackmarlin.kafka;

import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.core.spi.DataScope;
import dev.blackmarlin.core.tx.Transactions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * {@link Events} for tests, without a broker: keeps what's published, and can hand it to the
 * app's {@link Consumer} methods. Put it in place of Kafka with
 * {@code TestApp.builder(AppModule.class).override(Events.class, events)}:
 *
 * <pre>{@code
 * TestEvents events = new TestEvents();
 * try (TestApp app = TestApp.builder(AppModule.class).override(Events.class, events).start()) {
 *     app.client().post("/orders", order);
 *     OrderPlaced placed = events.assertPublished(OrderPlaced.class, e -> e.total().signum() > 0);
 *     events.deliver();   // runs the app's consumers for what was published
 * }
 * }</pre>
 *
 * <p>Events are validated and written to JSON and back, as Kafka would carry them. One published
 * inside a transaction shows up once the transaction commits, and never if it rolls back, as with
 * the outbox.
 */
public final class TestEvents implements Events {

    /**
     * A published event, with its topic and key.
     *
     * @param trace the trace it was published in, which consumers continue; {@code null} outside one
     */
    public record Published(String topic, String key, Object event, String tenant, TraceContext trace) {

        public Published(String topic, String key, Object event, String tenant) {
            this(topic, key, event, tenant, null);
        }
    }

    private final Kafka.EventTypes types = Kafka.EventTypes.load(TestEvents.class.getClassLoader());
    private final List<Published> published = new ArrayList<>();
    private int delivered;
    private List<Consumers.Definition<?>> consumers = List.of();
    private volatile DataScope scope;
    private volatile List<Transactions> transactions = List.of();

    @Override
    public void publish(Object event) {
        if (event == null) {
            throw new IllegalArgumentException("events.publish(null): pass an @Event record.");
        }
        EventType<Object> type = types.of(event.getClass());
        type.validate(event);
        Object copy = type.read(dev.blackmarlin.core.json.Json.writeBytes(event), type.name(event));
        String s = scope == null ? null : scope.dataScope();
        String tenant = s != null && s.startsWith("tenant:") ? s.substring("tenant:".length()) : null;
        Published p = new Published(type.topic(), type.key(event), copy, tenant, TraceContext.current().orElse(null));
        for (Transactions tx : transactions) {
            if (tx.active()) {
                tx.afterCommit(() -> add(p));
                return;
            }
        }
        add(p);
    }

    private synchronized void add(Published p) {
        published.add(p);
    }

    /** Everything published so far, in order. */
    public synchronized List<Published> published() {
        return List.copyOf(published);
    }

    /** The events of one type published so far. */
    public synchronized <T> List<T> published(Class<T> type) {
        return published.stream().map(Published::event).filter(type::isInstance).map(type::cast).toList();
    }

    /**
     * The first published event of {@code type} that matches, or an AssertionError listing what was
     * published.
     */
    public synchronized <T> T assertPublished(Class<T> type, Predicate<? super T> matching) {
        for (T event : published(type)) {
            if (matching.test(event)) {
                return event;
            }
        }
        throw new AssertionError("No " + type.getSimpleName() + " matching was published. Published: "
            + (published.isEmpty() ? "nothing" : published.stream().map(p -> p.topic() + " " + p.event()).toList()));
    }

    /** Fails when anything was published. */
    public synchronized void assertNothingPublished() {
        if (!published.isEmpty()) {
            throw new AssertionError("Expected no events, but these were published: "
                + published.stream().map(p -> p.topic() + " " + p.event()).toList());
        }
    }

    /**
     * Runs the app's consumers, on this thread, for each event published since the last call, in
     * order, and returns how many events were delivered. A consumer that throws fails the test.
     */
    public int deliver() throws Exception {
        List<Published> pending;
        synchronized (this) {
            pending = List.copyOf(published.subList(delivered, published.size()));
            delivered = published.size();
        }
        long offset = 0;
        for (Published p : pending) {
            for (Consumers.Definition<?> d : consumers) {
                if (d.type().topic().equals(p.topic())) {
                    run(d, p, offset);
                }
            }
            offset++;
        }
        return pending.size();
    }

    /** Forgets what was published. */
    public synchronized void clear() {
        published.clear();
        delivered = 0;
    }

    @SuppressWarnings("unchecked")
    private <T> void run(Consumers.Definition<T> d, Published p, long offset) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        if (p.tenant() != null) {
            headers.put(Kafka.TENANT_HEADER, p.tenant());
        }
        if (p.trace() != null) {
            headers.put(TraceContext.TRACEPARENT, p.trace().traceparent());
            if (p.trace().traceState() != null) {
                headers.put(TraceContext.TRACESTATE, p.trace().traceState());
            }
        }
        EventContext context = new EventContext(p.topic(), 0, offset, p.key(), headers, Instant.now(), 1);
        T event = (T) p.event();
        TraceContext trace = TraceContext.continuedOrStarted(headers.get(TraceContext.TRACEPARENT),
            headers.get(TraceContext.TRACESTATE));
        TraceContext.runIn(trace, () -> {
            if (scope != null && p.tenant() != null) {
                scope.runIn("tenant:" + p.tenant(), () -> {
                    d.handle(event, context);
                    return null;
                });
            } else {
                d.handle(event, context);
            }
            return null;
        });
    }

    Kafka.EventTypes types() {
        return types;
    }

    synchronized List<Consumers.Definition<?>> consumers() {
        return consumers;
    }

    synchronized void attach(List<Consumers.Definition<?>> consumers, List<Transactions> transactions, DataScope scope) {
        this.consumers = List.copyOf(consumers);
        this.transactions = List.copyOf(transactions);
        this.scope = scope;
    }
}
