package dev.blackmarlin.core.query;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * The SQL statements one request ran, in order, and the HTTP calls it made to other services.
 * Black Marlin binds a log for every request; the data layer records each statement in it and
 * marlin-client each call. {@code @QueryBudget} counts statements only; the Dev UI and tests read
 * both. Outside a request nothing is recorded unless the work runs inside {@link #capture}.
 *
 * <pre>{@code
 * QueryLog log = QueryLog.capture(() -> orders.findDetailsById(id));
 * assertEquals(3, log.count());
 * }</pre>
 */
public final class QueryLog {

    /** At most this many statements are kept per log; the count goes on. */
    static final int KEEP = 200;

    private static final ScopedValue<QueryLog> CURRENT = ScopedValue.newInstance();

    /**
     * One statement.
     *
     * @param sql    the SQL as sent, with {@code ?} placeholders and no values
     * @param start  when it was sent, in nanoseconds after the log began
     * @param nanos  how long it took, from sending it to reading the last row
     * @param rows   rows read or changed, or -1 when it failed
     */
    public record Statement(String sql, long start, long nanos, int rows) {

        public boolean failed() {
            return rows < 0;
        }
    }

    /**
     * One HTTP call to another service.
     *
     * @param method the HTTP method
     * @param target the URL without its query string, which can hold keys
     * @param start  when it was sent, in nanoseconds after the log began
     * @param nanos  how long it took, retries included
     * @param status the response status, or -1 when no response came
     */
    public record Call(String method, String target, long start, long nanos, int status) {

        public boolean failed() {
            return status < 0 || status >= 500;
        }
    }

    private final QueryLog parent;
    private final long began = System.nanoTime();
    private final List<Statement> statements = new ArrayList<>();
    private final List<Call> calls = new ArrayList<>();
    private int count;
    private long nanos;
    private int callCount;

    private QueryLog(QueryLog parent) {
        this.parent = parent;
    }

    /** A new log for one request. */
    public static QueryLog create() {
        return new QueryLog(null);
    }

    /** Runs {@code work} with {@code log} as the current log. */
    public static void run(QueryLog log, Runnable work) {
        ScopedValue.where(CURRENT, log).run(work);
    }

    /**
     * Runs {@code work} and returns the statements it ran. They also count in the surrounding
     * request, if there is one.
     */
    public static QueryLog capture(Runnable work) {
        QueryLog log = new QueryLog(CURRENT.isBound() ? CURRENT.get() : null);
        ScopedValue.where(CURRENT, log).run(work);
        return log;
    }

    /** The log statements are recorded in right now. */
    public static Optional<QueryLog> current() {
        return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
    }

    /**
     * {@code task}, wrapped to record in the current log while it runs on another thread. Scoped
     * values aren't inherited by new threads, so work handed to them carries the log this way.
     */
    public static <T> Callable<T> carry(Callable<T> task) {
        if (!CURRENT.isBound()) {
            return task;
        }
        QueryLog log = CURRENT.get();
        return () -> ScopedValue.where(CURRENT, log).call(task::call);
    }

    /**
     * Records a statement in the current log, if there is one. The data layer calls this; there's
     * no need to call it from application code.
     */
    public static void record(String sql, long nanos, int rows) {
        if (CURRENT.isBound()) {
            CURRENT.get().add(sql, System.nanoTime() - nanos, nanos, rows);
        }
    }

    /**
     * Records an HTTP call in the current log, if there is one. marlin-client calls this; there's
     * no need to call it from application code.
     */
    public static void recordCall(String method, String target, long nanos, int status) {
        if (CURRENT.isBound()) {
            CURRENT.get().addCall(method, target, System.nanoTime() - nanos, nanos, status);
        }
    }

    private void addCall(String method, String target, long sent, long took, int status) {
        synchronized (this) {
            callCount++;
            if (calls.size() < KEEP) {
                calls.add(new Call(method, target, Math.max(0, sent - began), took, status));
            }
        }
        if (parent != null) {
            parent.addCall(method, target, sent, took, status);
        }
    }

    /** How many HTTP calls were made. */
    public synchronized int callCount() {
        return callCount;
    }

    /** The HTTP calls, in order: the first 200 when more were made. */
    public synchronized List<Call> calls() {
        return List.copyOf(calls);
    }

    private void add(String sql, long sent, long took, int rows) {
        synchronized (this) {
            count++;
            nanos += took;
            if (statements.size() < KEEP) {
                statements.add(new Statement(sql, Math.max(0, sent - began), took, rows));
            }
        }
        if (parent != null) {
            parent.add(sql, sent, took, rows);
        }
    }

    /** How many statements ran. */
    public synchronized int count() {
        return count;
    }

    /** The time spent in them. */
    public synchronized Duration time() {
        return Duration.ofNanos(nanos);
    }

    /** The statements, in order: the first 200 when more ran. */
    public synchronized List<Statement> statements() {
        return List.copyOf(statements);
    }

    /**
     * The statements that ran more than once, with how often, most frequent first. The same SQL
     * many times in one request is usually a query in a loop.
     */
    public synchronized Map<String, Integer> repeated() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Statement s : statements) {
            counts.merge(s.sql(), 1, Integer::sum);
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        counts.entrySet().stream().filter(e -> e.getValue() > 1)
            .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
            .forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }
}
