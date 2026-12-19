package dev.blackmarlin.dev;

import dev.blackmarlin.core.http.CompletedRequest;
import dev.blackmarlin.core.query.QueryLog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The last requests the app answered, with the SQL each ran and the HTTP calls it made, for the Dev UI's timeline. */
final class RecentRequests {

    /** How many requests the Dev UI keeps. */
    static final int KEEP = 50;

    /** A statement repeated this often in one request is called out as a likely loop. */
    static final int LOOP = 3;

    private final Deque<Map<String, Object>> requests = new ArrayDeque<>();
    private long next = 1;

    /** Keeps {@code done}, unless it's one of Black Marlin's own routes. */
    void add(CompletedRequest done) {
        if (done.internal()) {
            return;
        }
        synchronized (this) {
            requests.addFirst(describe(next++, done));
            while (requests.size() > KEEP) {
                requests.removeLast();
            }
        }
    }

    /** The kept requests, newest first. */
    synchronized List<Map<String, Object>> list() {
        return List.copyOf(requests);
    }

    private static Map<String, Object> describe(long id, CompletedRequest done) {
        QueryLog log = done.queries();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("requestId", done.requestId());
        out.put("method", done.method());
        out.put("path", done.path());
        out.put("route", done.route());
        out.put("status", done.status());
        out.put("ms", millis(done.time().toNanos()));
        out.put("at", done.at().toString());
        out.put("count", log.count());
        out.put("sqlMs", millis(log.time().toNanos()));
        List<Map<String, Object>> repeated = new ArrayList<>();
        log.repeated().forEach((sql, times) -> repeated.add(Map.of("sql", sql, "times", times, "loop", times >= LOOP)));
        out.put("repeated", repeated);
        List<Map<String, Object>> statements = new ArrayList<>();
        for (QueryLog.Statement s : log.statements()) {
            Map<String, Object> statement = new LinkedHashMap<>();
            statement.put("sql", s.sql());
            statement.put("startMs", millis(s.start()));
            statement.put("ms", millis(s.nanos()));
            statement.put("rows", s.failed() ? null : s.rows());
            statement.put("failed", s.failed());
            statements.add(statement);
        }
        out.put("statements", statements);
        out.put("callCount", log.callCount());
        List<Map<String, Object>> calls = new ArrayList<>();
        for (QueryLog.Call c : log.calls()) {
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("method", c.method());
            call.put("target", c.target());
            call.put("startMs", millis(c.start()));
            call.put("ms", millis(c.nanos()));
            call.put("status", c.status() < 0 ? null : c.status());
            call.put("failed", c.failed());
            calls.add(call);
        }
        out.put("calls", calls);
        return out;
    }

    /** Milliseconds, to the hundredth. */
    private static double millis(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }
}
