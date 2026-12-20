package dev.blackmarlin.data;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The Dev UI's SQL console (ADR 0042): runs what a developer types against the app's database, on
 * a connection of its own, in a read-only transaction unless {@code marlin.dev.console.writes} is
 * on. Only in the dev profile, and only for requests from this machine.
 */
final class DataConsole {

    static final String DEV_HEADER = "X-Marlin-Dev";
    /** Rows counted past {@code max-rows} before the console stops counting. */
    private static final int COUNT_LIMIT = 10_000;
    /** A cell longer than this is cut, so one large value can't fill the page. */
    private static final int CELL_LIMIT = 2_000;
    private static final long IDLE_CLOSE_MINUTES = 5;
    /** How long changes wait for Commit or Roll back before they're rolled back. */
    static final long PENDING_MINUTES = 2;

    record Settings(boolean writes, Duration timeout, int maxRows) {

        static Settings of(Config config) {
            return new Settings(config.getBoolean("marlin.dev.console.writes", false),
                config.getDuration("marlin.dev.console.timeout", Duration.ofSeconds(5)),
                Math.clamp(config.getInt("marlin.dev.console.max-rows", 500), 1, 10_000));
        }

        Map<String, Object> describe() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("writes", writes);
            out.put("pendingMinutes", PENDING_MINUTES);
            out.put("timeoutMs", timeout.toMillis());
            out.put("maxRows", maxRows);
            return out;
        }
    }

    private final Supplier<Db> db;
    private final Settings settings;
    private final ReentrantLock running = new ReentrantLock();
    private volatile Statement current;
    private Connection connection;
    private long lastUsed;
    private ScheduledExecutorService closer;
    /** Whether the connection holds a transaction that changed data and waits for a decision. */
    private volatile boolean pending;
    /** Whether the last such transaction was rolled back for waiting too long. */
    private volatile boolean expired;

    DataConsole(Supplier<Db> db, Settings settings) {
        this.db = db;
        this.settings = settings;
    }

    /**
     * Whether the console is on: by {@code marlin.dev.console.enabled} (default: on with the Dev
     * UI), and only in the dev profile. Switched on in another profile, the app doesn't start.
     */
    static boolean enabled(Config config, boolean devUi) {
        boolean dev = config.hasProfile("dev");
        if (!dev && config.getBoolean("marlin.dev.console.enabled", false)) {
            throw new ConfigException("marlin.dev.console.enabled is on in the " + String.join(", ", config.profiles())
                + " profile. The SQL console only runs in dev; remove the key or set it to false.");
        }
        return devUi && dev && config.getBoolean("marlin.dev.console.enabled", true);
    }

    /** Whether the request came from this machine, directly: a proxy's forwarded address counts too. */
    static boolean local(Context ctx) {
        if (!loopback(ctx.remoteAddress())) {
            return false;
        }
        String forwarded = ctx.header("X-Forwarded-For").orElse("");
        for (String hop : forwarded.split(",")) {
            if (!hop.isBlank() && !loopback(hop.trim())) {
                return false;
            }
        }
        return true;
    }

    static boolean loopback(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String host = address.startsWith("[") && address.endsWith("]") ? address.substring(1, address.length() - 1) : address;
        // Only literal addresses: a name here would mean a DNS lookup per request.
        if (!host.matches("[0-9a-fA-F:.%]+")) {
            return false;
        }
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    void install(MarlinApp app) {
        app.internalRoute(HttpMethod.POST, "/_marlin/api/data/query", ctx -> {
            guard(ctx, "run a query");
            Map<?, ?> body = body(ctx);
            Object sql = body.get("sql");
            if (!(sql instanceof String text) || text.isBlank()) {
                throw new HttpStatusException(400, "Send the SQL to run as {\"sql\": \"select ...\"}.");
            }
            List<Object> params = body.get("params") instanceof List<?> list ? new ArrayList<>(list) : List.of();
            ctx.json(run(text.strip(), params, Boolean.TRUE.equals(body.get("explain"))));
        }, "marlin-data#console-query");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/data/cancel", ctx -> {
            guard(ctx, "cancel a query");
            Statement s = current;
            boolean cancelled = false;
            if (s != null) {
                try {
                    s.cancel();
                    cancelled = true;
                } catch (SQLException e) {
                    throw new HttpStatusException(500, "Couldn't cancel the query: " + e.getMessage());
                }
            }
            ctx.json(Map.of("cancelled", cancelled));
        }, "marlin-data#console-cancel");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/data/commit", ctx -> {
            guard(ctx, "commit");
            ctx.json(commit());
        }, "marlin-data#console-commit");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/data/rollback", ctx -> {
            guard(ctx, "roll back");
            ctx.json(rollback());
        }, "marlin-data#console-rollback");
        app.onShutdown("marlin-data console", this::close);
    }

    private static void guard(Context ctx, String action) {
        if (!local(ctx)) {
            throw new HttpStatusException(404, "Not found.");
        }
        if (ctx.header(DEV_HEADER).isEmpty()) {
            throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to " + action + "; the Dev UI does.");
        }
    }

    private static Map<?, ?> body(Context ctx) {
        try {
            return Json.parse(ctx.bodyText()) instanceof Map<?, ?> map ? map : Map.of();
        } catch (RuntimeException e) {
            throw new HttpStatusException(400, "The body isn't JSON. Send {\"sql\": \"select ...\", \"params\": []}.");
        }
    }

    /**
     * Runs one statement, or a script of several when it has no parameters. Read-only, it's rolled
     * back. With writes on, a transaction that changed something stays open until {@link #commit()}
     * or {@link #rollback()}, and later queries run inside it, so the change can be checked first.
     */
    Map<String, Object> run(String sql, List<Object> params, boolean explain) {
        if (!running.tryLock()) {
            throw new HttpStatusException(409, "A query is still running. Wait for it, or cancel it.");
        }
        try {
            Connection c = connection();
            long start = System.nanoTime();
            List<Map<String, Object>> results = new ArrayList<>();
            String note = null;
            boolean wasPending = pending;
            boolean keep = false;
            try {
                if (pending) {
                    timeout(c);
                } else {
                    begin(c, !settings.writes());
                }
                if (explain) {
                    // explain analyze runs the statement: inside a savepoint, so it changes nothing.
                    savepoint(c, "savepoint marlin_explain");
                    try {
                        results.add(execute(c, "explain (analyze, buffers) " + sql, params).getFirst());
                    } catch (SQLException e) {
                        if (!"25006".equals(e.getSQLState())) {
                            throw e;
                        }
                        // A write can't be analyzed in a read-only transaction: show the plan without running it.
                        savepoint(c, "rollback to savepoint marlin_explain");
                        results.add(execute(c, "explain " + sql, params).getFirst());
                        note = "This changes data and writes are off, so it wasn't run: this is the plan without timings.";
                    }
                    savepoint(c, "rollback to savepoint marlin_explain");
                    keep = pending;
                } else {
                    results.addAll(execute(c, sql, params));
                    keep = settings.writes() && changed(c);
                }
            } catch (SQLException e) {
                keep = false;
                Map<String, Object> failed = failure(e, sql, start);
                if (wasPending) {
                    failed.put("note", "The open transaction was rolled back, so nothing it changed was saved.");
                }
                return failed;
            } finally {
                if (!keep) {
                    rollback(c);
                }
                if (keep && !pending) {
                    expired = false;
                }
                pending = keep;
                lastUsed = System.nanoTime();
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("results", results);
            out.put("ms", millis(System.nanoTime() - start));
            out.put("note", note);
            out.put("pending", pending);
            return out;
        } finally {
            running.unlock();
        }
    }

    /** Saves what the open transaction changed. */
    Map<String, Object> commit() {
        return finish(true);
    }

    /** Throws away what the open transaction changed. */
    Map<String, Object> rollback() {
        return finish(false);
    }

    private Map<String, Object> finish(boolean commit) {
        if (!running.tryLock()) {
            throw new HttpStatusException(409, "A query is still running. Wait for it, or cancel it.");
        }
        try {
            if (!pending) {
                throw new HttpStatusException(409, expired
                    ? "Nothing to " + (commit ? "commit" : "roll back") + ": the changes were rolled back after "
                        + PENDING_MINUTES + " minutes without a decision."
                    : "Nothing to " + (commit ? "commit" : "roll back") + ": no statement has changed data since the last one.");
            }
            Connection c = connection;
            try {
                if (commit) {
                    c.commit();
                } else {
                    c.rollback();
                }
            } catch (SQLException e) {
                rollback(c);
                throw new HttpStatusException(500, "Couldn't " + (commit ? "commit" : "roll back") + ": " + e.getMessage()
                    + ". Nothing was saved.");
            } finally {
                pending = false;
                lastUsed = System.nanoTime();
            }
            return Map.of(commit ? "committed" : "rolledBack", true);
        } finally {
            running.unlock();
        }
    }

    /** Whether this transaction has written anything: Postgres gives it an id only then. */
    private static boolean changed(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("select pg_current_xact_id_if_assigned() is not null")) {
            return rs.next() && rs.getBoolean(1);
        }
    }

    private static void savepoint(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private void begin(Connection c, boolean readOnly) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(readOnly ? "set transaction read only" : "set transaction read write");
        }
        timeout(c);
    }

    private void timeout(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("set local statement_timeout = " + settings.timeout().toMillis());
        }
    }

    private List<Map<String, Object>> execute(Connection c, String sql, List<Object> params) throws SQLException {
        List<Map<String, Object>> results = new ArrayList<>();
        // Without parameters, a plain statement: a ? in the SQL (such as jsonb's ? operator) stays SQL.
        Statement s = params.isEmpty() ? c.createStatement() : c.prepareStatement(sql);
        current = s;
        try (s) {
            if (s instanceof PreparedStatement p) {
                for (int i = 0; i < params.size(); i++) {
                    Object v = params.get(i);
                    if (v == null) {
                        p.setNull(i + 1, Types.OTHER);
                    } else {
                        // Untyped, so Postgres infers each value's type from where it's used, as psql does.
                        p.setObject(i + 1, String.valueOf(v), Types.OTHER);
                    }
                }
            }
            s.setFetchSize(settings.maxRows() + 1);
            boolean rows = s instanceof PreparedStatement p ? p.execute() : s.execute(sql);
            while (true) {
                if (rows) {
                    try (ResultSet rs = s.getResultSet()) {
                        results.add(rows(rs));
                    }
                } else {
                    int count = s.getUpdateCount();
                    if (count == -1) {
                        break;
                    }
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("updated", count);
                    results.add(r);
                }
                rows = s.getMoreResults();
            }
        } finally {
            current = null;
        }
        return results;
    }

    private Map<String, Object> rows(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int n = meta.getColumnCount();
        List<Map<String, Object>> columns = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("name", meta.getColumnLabel(i));
            col.put("type", meta.getColumnTypeName(i));
            columns.add(col);
        }
        List<List<Object>> rows = new ArrayList<>();
        int more = 0;
        while (rs.next()) {
            if (rows.size() < settings.maxRows()) {
                List<Object> row = new ArrayList<>(n);
                for (int i = 1; i <= n; i++) {
                    row.add(cell(rs, meta, i));
                }
                rows.add(row);
            } else if (++more >= COUNT_LIMIT) {
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("more", more);
        out.put("moreCounted", more < COUNT_LIMIT);
        return out;
    }

    /** A value as psql would show it: numbers and booleans as such, bytea as hex, the rest as Postgres writes it. */
    private static Object cell(ResultSet rs, ResultSetMetaData meta, int i) throws SQLException {
        String type = meta.getColumnTypeName(i);
        switch (type) {
            case "bool" -> {
                boolean v = rs.getBoolean(i);
                return rs.wasNull() ? null : v;
            }
            case "int2", "int4", "float4", "float8" -> {
                Object v = rs.getObject(i);
                return v instanceof Number num && Double.isFinite(num.doubleValue()) ? num : v == null ? null : String.valueOf(v);
            }
            case "int8" -> {
                long v = rs.getLong(i);
                if (rs.wasNull()) {
                    return null;
                }
                // Larger than JavaScript's numbers hold exactly: send the digits.
                return Math.abs(v) <= (1L << 53) ? (Object) v : Long.toString(v);
            }
            case "bytea" -> {
                byte[] v = rs.getBytes(i);
                if (v == null) {
                    return null;
                }
                String hex = HexFormat.of().formatHex(v, 0, Math.min(v.length, 32));
                return "\\x" + hex + (v.length > 32 ? "… (" + v.length + " bytes)" : "");
            }
            default -> {
                String v = rs.getString(i);
                return v == null || v.length() <= CELL_LIMIT ? v : v.substring(0, CELL_LIMIT) + "… (" + v.length() + " characters)";
            }
        }
    }

    private static Map<String, Object> failure(SQLException e, String sql, long start) {
        Map<String, Object> out = new LinkedHashMap<>();
        String state = e.getSQLState();
        String message = e.getMessage();
        String hint = switch (state == null ? "" : state) {
            case "25006" -> "Writes are off: the console runs read-only transactions. Set marlin.dev.console.writes: true in"
                + " application-dev.yml to run insert, update, delete and DDL.";
            case "57014" -> "Postgres stopped it: it ran past marlin.dev.console.timeout, or it was cancelled.";
            default -> null;
        };
        out.put("error", message);
        out.put("sqlState", state);
        out.put("hint", hint);
        out.put("ms", millis(System.nanoTime() - start));
        return out;
    }

    private synchronized Connection connection() {
        try {
            if (connection != null && !connection.isClosed() && connection.isValid(1)) {
                return connection;
            }
            Db database = db.get();
            if (database == null) {
                throw new HttpStatusException(404, "This app provides no Db, so there's no database to query.");
            }
            // A new connection has no open transaction, whatever the last one had.
            pending = false;
            connection = database.connectAlone();
            connection.setAutoCommit(false);
            if (closer == null) {
                closer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("marlin-console").factory());
                closer.scheduleWithFixedDelay(this::closeIdle, 15, 15, TimeUnit.SECONDS);
            }
            return connection;
        } catch (SQLException e) {
            throw new HttpStatusException(503, "Couldn't connect to the database: " + e.getMessage());
        }
    }

    /** Closes the connection after a few minutes without queries, so it isn't held all day. */
    private void closeIdle() {
        if (!running.tryLock()) {
            return;
        }
        try {
            long idle = System.nanoTime() - lastUsed;
            if (pending && idle >= TimeUnit.MINUTES.toNanos(PENDING_MINUTES)) {
                // Uncommitted changes hold locks: roll them back rather than keep them all day.
                rollback(connection);
                pending = false;
                expired = true;
            }
            if (!pending && idle >= TimeUnit.MINUTES.toNanos(IDLE_CLOSE_MINUTES)) {
                synchronized (this) {
                    closeConnection();
                }
            }
        } finally {
            running.unlock();
        }
    }

    private void closeConnection() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Closing anyway.
            }
            connection = null;
        }
    }

    synchronized void close() {
        closeConnection();
        if (closer != null) {
            closer.shutdownNow();
        }
    }

    private static void rollback(Connection c) {
        try {
            c.rollback();
        } catch (SQLException ignored) {
            // The next query checks the connection and opens a new one if this one broke.
        }
    }

    private static double millis(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }
}
