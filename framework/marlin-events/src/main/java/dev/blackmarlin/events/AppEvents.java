package dev.blackmarlin.events;

import dev.blackmarlin.core.inject.Container;
import dev.blackmarlin.core.tracing.TraceContext;
import dev.blackmarlin.core.tx.Transactions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Sends events to the app's {@link OnEvent} methods, inside this process (ADR 0089). Inject it
 * where something happens:
 *
 * <pre>{@code
 * appEvents.emit(new OrderPlaced(order.id(), order.email(), order.total()));
 * }</pre>
 *
 * <p>A listener takes the event's type, or an interface it implements, so one listener can take a
 * sealed family of events. Generated wiring registers the listeners, one line per method:
 *
 * <pre>{@code
 * AppEvents.of(c).on(OrderPlaced.class, event -> receipts.send(event), OnEvent.When.AFTER_COMMIT, false, 0,
 *     "Receipts#send");
 * }</pre>
 */
public final class AppEvents {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.events");
    /** How deep listeners may emit events whose listeners emit more, before it's taken for a cycle. */
    static final int MAX_DEPTH = 16;
    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    /** Handles one event. */
    @FunctionalInterface
    public interface Listener<T> {
        void on(T event) throws Exception;
    }

    /** One listener method; {@code source} names it, such as {@code Receipts#send}. */
    public record Definition<T>(Class<T> type, Listener<T> listener, OnEvent.When when, boolean async, int order,
                                String source) {
    }

    private final Container container;
    private final List<Definition<?>> listeners = new ArrayList<>();
    private final Map<Class<?>, List<Definition<?>>> byType = new ConcurrentHashMap<>();
    private final List<Recording> recordings = new CopyOnWriteArrayList<>();
    private volatile List<Transactions> transactions;

    private AppEvents(Container container) {
        this.container = container;
    }

    /** The app's events, created on first use. */
    public static AppEvents of(Container container) {
        synchronized (container) {
            return container.find(AppEvents.class).orElseGet(() -> {
                AppEvents events = new AppEvents(container);
                container.register(AppEvents.class, events);
                return events;
            });
        }
    }

    /** Registers a listener; generated wiring calls it once per {@code @OnEvent} method. */
    public synchronized <T> void on(Class<T> type, Listener<T> listener, OnEvent.When when, boolean async, int order,
                                    String source) {
        listeners.add(new Definition<>(Objects.requireNonNull(type), Objects.requireNonNull(listener),
            Objects.requireNonNull(when), async, order, Objects.requireNonNull(source)));
        byType.clear();
    }

    /** Every listener, in the order they run for an event they all take. */
    public synchronized List<Definition<?>> listeners() {
        return sorted(listeners);
    }

    /**
     * Sends {@code event} to its listeners. {@code NOW} listeners run before this returns, and what
     * one throws comes out of here; {@code AFTER_COMMIT} ones wait for the current transaction.
     *
     * @param event the event, usually a record
     */
    public void emit(Object event) {
        Objects.requireNonNull(event, "emit takes an event, such as new OrderPlaced(order.id()); it was null.");
        for (Recording recording : recordings) {
            recording.seen.add(event);
        }
        List<Definition<?>> chosen = byType.computeIfAbsent(event.getClass(), this::listenersFor);
        if (chosen.isEmpty()) {
            return;
        }
        int[] depth = DEPTH.get();
        if (depth[0] >= MAX_DEPTH) {
            throw new IllegalStateException(event.getClass().getSimpleName() + " was emitted " + MAX_DEPTH + " events deep:"
                + " a listener emits an event whose listeners emit it again. Break the cycle, such as by emitting a"
                + " different event, or by checking whether the work is done already.");
        }
        TraceContext trace = TraceContext.current().orElse(null);
        depth[0]++;
        try {
            for (Definition<?> definition : chosen) {
                if (definition.when() == OnEvent.When.AFTER_COMMIT) {
                    afterCommit(() -> run(definition, event, trace));
                } else {
                    run(definition, event, trace);
                }
            }
        } finally {
            depth[0]--;
        }
    }

    /**
     * Starts keeping every emitted event, for tests:
     *
     * <pre>{@code
     * try (AppEvents.Recording seen = appEvents.record()) {
     *     client.post("/orders", new NewOrder("Blue shoes"));
     *     assertEquals(1, seen.of(OrderPlaced.class).size());
     * }
     * }</pre>
     */
    public Recording record() {
        Recording recording = new Recording(this);
        recordings.add(recording);
        return recording;
    }

    /** The events emitted while it was open, in order. */
    public static final class Recording implements AutoCloseable {

        private final AppEvents events;
        private final List<Object> seen = new CopyOnWriteArrayList<>();

        private Recording(AppEvents events) {
            this.events = events;
        }

        /** Every event emitted so far. */
        public List<Object> all() {
            return List.copyOf(seen);
        }

        /** The events of one type, or of the types that implement it. */
        public <T> List<T> of(Class<T> type) {
            return seen.stream().filter(type::isInstance).map(type::cast).toList();
        }

        @Override
        public void close() {
            events.recordings.remove(this);
        }
    }

    private void run(Definition<?> definition, Object event, TraceContext trace) {
        if (definition.async()) {
            Thread.ofVirtual().name("event-" + definition.source()).start(() -> {
                try {
                    call(definition, event, trace);
                } catch (Exception | Error e) {
                    LOG.log(System.Logger.Level.ERROR, definition.source() + " failed on " + event.getClass().getSimpleName()
                        + ". It ran on its own thread (async = true), so the emitter carried on.", e);
                }
            });
            return;
        }
        try {
            call(definition, event, trace);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ListenerException(definition.source() + " failed on " + event.getClass().getSimpleName() + ": "
                + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void call(Definition<T> definition, Object event, TraceContext trace) throws Exception {
        Listener<T> listener = definition.listener();
        T typed = (T) event;
        if (trace == null || TraceContext.current().orElse(null) == trace) {
            listener.on(typed);
        } else {
            TraceContext.runIn(trace, () -> {
                listener.on(typed);
                return null;
            });
        }
    }

    private void afterCommit(Runnable action) {
        for (Transactions tx : transactions()) {
            if (tx.active()) {
                tx.afterCommit(action);
                return;
            }
        }
        action.run();
    }

    private List<Transactions> transactions() {
        List<Transactions> found = transactions;
        if (found == null) {
            Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            found = container.all().values().stream().filter(Transactions.class::isInstance).filter(seen::add)
                .map(Transactions.class::cast).toList();
            // Kept once there is one: an event emitted while the app starts may come before its database.
            if (!found.isEmpty()) {
                transactions = found;
            }
        }
        return found;
    }

    private synchronized List<Definition<?>> listenersFor(Class<?> type) {
        List<Definition<?>> out = new ArrayList<>();
        for (Definition<?> definition : listeners) {
            if (definition.type().isAssignableFrom(type)) {
                out.add(definition);
            }
        }
        return sorted(out);
    }

    private static List<Definition<?>> sorted(List<Definition<?>> list) {
        List<Definition<?>> out = new ArrayList<>(list);
        out.sort(Comparator.<Definition<?>>comparingInt(Definition::order).thenComparing(Definition::source));
        return List.copyOf(out);
    }
}
