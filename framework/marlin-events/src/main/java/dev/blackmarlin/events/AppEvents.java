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
    /** The listeners running on this thread, outermost first, as {@code Ping → Listeners#pong}. */
    private static final ThreadLocal<java.util.ArrayDeque<String>> CHAIN = ThreadLocal.withInitial(java.util.ArrayDeque::new);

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
    /** What the Dev UI shows, kept only when it's on; see {@link #keepRecent}. */
    private volatile Recent recent;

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
        Recent kept = recent;
        if (kept != null) {
            kept.emitted(event, chosen.size());
        }
        if (chosen.isEmpty()) {
            return;
        }
        java.util.ArrayDeque<String> chain = CHAIN.get();
        if (chain.size() >= MAX_DEPTH) {
            throw new IllegalStateException(event.getClass().getSimpleName() + " was emitted " + MAX_DEPTH + " events deep:"
                + " a listener emits an event whose listeners emit it again: " + cycle(event.getClass(), chain)
                + ". Break the cycle, such as by emitting a different event, or by checking whether the work is done"
                + " already.");
        }
        TraceContext trace = TraceContext.current().orElse(null);
        for (Definition<?> definition : chosen) {
            if (definition.when() == OnEvent.When.AFTER_COMMIT) {
                afterCommit(() -> {
                    try {
                        run(definition, event, trace);
                    } catch (RuntimeException | Error e) {
                        failed(definition, event, e);
                        throw e;
                    }
                });
            } else {
                run(definition, event, trace);
            }
        }
    }

    /**
     * The steps that repeat, from the last listener that took an event of this class:
     * {@code OrderPlaced → Receipts#send, ReceiptSent → Orders#confirm, then OrderPlaced again}.
     */
    private static String cycle(Class<?> type, java.util.ArrayDeque<String> chain) {
        List<String> steps = new ArrayList<>(chain);
        String prefix = type.getSimpleName() + " → ";
        int from = Math.max(0, steps.size() - 4);
        for (int i = steps.size() - 1; i >= 0; i--) {
            if (steps.get(i).startsWith(prefix)) {
                from = i;
                break;
            }
        }
        return String.join(", ", steps.subList(from, steps.size())) + ", then " + type.getSimpleName() + " again";
    }

    /**
     * Keeps the last {@code size} emits and listener failures for the Dev UI, and counts emits by
     * type. marlin-events turns it on when the Dev UI is on; otherwise emitting keeps nothing.
     */
    public void keepRecent(int size) {
        recent = size <= 0 ? null : new Recent(size);
    }

    /**
     * What the Dev UI's App events section shows: each event type with its listeners and how
     * often it was emitted, the recent emits, and the listener failures that didn't reach the
     * emitter. Empty lists before {@link #keepRecent}.
     */
    public Map<String, Object> describe() {
        Recent kept = recent;
        Map<Class<?>, Long> counts = kept == null ? Map.of() : kept.counts();
        Map<Class<?>, List<Definition<?>>> byListened = new java.util.LinkedHashMap<>();
        for (Definition<?> definition : listeners()) {
            byListened.computeIfAbsent(definition.type(), t -> new ArrayList<>()).add(definition);
        }
        for (Class<?> emitted : counts.keySet()) {
            if (byListened.keySet().stream().noneMatch(t -> t.isAssignableFrom(emitted))) {
                byListened.put(emitted, List.of());
            }
        }
        List<Map<String, Object>> types = new ArrayList<>();
        byListened.entrySet().stream().sorted(Comparator.comparing(e -> e.getKey().getSimpleName())).forEach(e -> {
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("type", e.getKey().getName());
            one.put("name", e.getKey().getSimpleName());
            one.put("emitted", counts.entrySet().stream().filter(c -> e.getKey().isAssignableFrom(c.getKey()))
                .mapToLong(Map.Entry::getValue).sum());
            List<Map<String, Object>> listening = new ArrayList<>();
            for (Definition<?> d : e.getValue()) {
                Map<String, Object> l = new java.util.LinkedHashMap<>();
                l.put("source", d.source());
                l.put("when", d.when().name());
                l.put("async", d.async());
                l.put("order", d.order());
                l.put("failures", kept == null ? 0 : kept.failuresOf(d.source()));
                listening.add(l);
            }
            one.put("listeners", listening);
            types.add(one);
        });
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("kept", kept == null ? 0 : kept.size);
        out.put("types", types);
        out.put("recent", kept == null ? List.of() : kept.emits());
        out.put("failures", kept == null ? List.of() : kept.failures());
        return out;
    }

    private void failed(Definition<?> definition, Object event, Throwable e) {
        Recent kept = recent;
        if (kept != null) {
            kept.failed(definition, event, e);
        }
    }

    /** The last emits and failures, newest first, and emits counted by class. */
    private static final class Recent {

        private final int size;
        private final java.util.ArrayDeque<Map<String, Object>> emits = new java.util.ArrayDeque<>();
        private final java.util.ArrayDeque<Map<String, Object>> failures = new java.util.ArrayDeque<>();
        private final Map<Class<?>, Long> counts = new java.util.HashMap<>();
        private final Map<String, Integer> failuresBySource = new java.util.HashMap<>();

        Recent(int size) {
            this.size = size;
        }

        synchronized void emitted(Object event, int listeners) {
            counts.merge(event.getClass(), 1L, Long::sum);
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("at", java.time.Instant.now().toString());
            one.put("name", event.getClass().getSimpleName());
            one.put("event", shortened(String.valueOf(event)));
            one.put("listeners", listeners);
            one.put("traceId", TraceContext.current().map(TraceContext::traceId).orElse(null));
            push(emits, one);
        }

        synchronized void failed(Definition<?> definition, Object event, Throwable e) {
            failuresBySource.merge(definition.source(), 1, Integer::sum);
            Map<String, Object> one = new java.util.LinkedHashMap<>();
            one.put("at", java.time.Instant.now().toString());
            one.put("source", definition.source());
            one.put("name", event.getClass().getSimpleName());
            one.put("event", shortened(String.valueOf(event)));
            one.put("how", definition.async() ? "async" : "after the commit");
            one.put("error", e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + shortened(e.getMessage())));
            push(failures, one);
        }

        private void push(java.util.ArrayDeque<Map<String, Object>> list, Map<String, Object> one) {
            list.addFirst(one);
            while (list.size() > size) {
                list.removeLast();
            }
        }

        synchronized Map<Class<?>, Long> counts() {
            return Map.copyOf(counts);
        }

        synchronized int failuresOf(String source) {
            return failuresBySource.getOrDefault(source, 0);
        }

        synchronized List<Map<String, Object>> emits() {
            return List.copyOf(emits);
        }

        synchronized List<Map<String, Object>> failures() {
            return List.copyOf(failures);
        }

        private static String shortened(String text) {
            return text.length() <= 300 ? text : text.substring(0, 299) + "…";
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
                    failed(definition, event, e);
                    LOG.log(System.Logger.Level.ERROR, definition.source() + " failed on " + event.getClass().getSimpleName()
                        + ". It ran on its own thread (async = true), so the emitter carried on.", e);
                }
            });
            return;
        }
        java.util.ArrayDeque<String> chain = CHAIN.get();
        chain.addLast(event.getClass().getSimpleName() + " → " + definition.source());
        try {
            call(definition, event, trace);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new ListenerException(definition.source() + " failed on " + event.getClass().getSimpleName() + ": "
                + e.getMessage(), e);
        } finally {
            chain.removeLast();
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
