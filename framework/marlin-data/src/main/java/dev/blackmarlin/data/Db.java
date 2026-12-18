package dev.blackmarlin.data;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.tx.Transactions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * JDBC access with a small connection pool, built with a fluent builder:
 *
 * <pre>{@code
 * Db db = Db.builder()
 *     .fromConfig(config, "db")   // db.url, db.user, db.password, db.pool-size
 *     .build();
 * List<User> users = db.query("select id, name from users", r -> new User(r.getLong(1), r.getString(2)));
 * }</pre>
 *
 * <p>Parameters can be anything the JDBC driver takes, plus {@code Instant}s, enums (as their
 * name), and {@link Sql#array} and {@link Sql#json} values.
 *
 * <p>Blocking calls are fine: requests run on virtual threads. The pool caps open connections;
 * a production pool (HikariCP-class) replaces this one before 1.0.
 *
 * <p>Inside a transaction ({@link #inTransaction}, or a {@code @Transactional} method), every
 * call on this Db joins it, on one connection. Outside one, each call is one statement in autocommit mode. The
 * transaction belongs to the thread that opened it: work handed to {@code async(...)} runs in
 * its own transactions.
 */
public final class Db implements Lifecycle, AutoCloseable, Transactions, HealthCheck {

    private final String url;
    private final String user;
    private final String password;
    private final Semaphore permits;
    private final int poolSize;
    private final BlockingQueue<Pooled> idle;
    private final long acquireTimeoutMs;
    /** The transaction open on this thread, for this Db. */
    private final ScopedValue<ConnectionTx> current = ScopedValue.newInstance();

    private Db(Builder b) {
        this.url = b.url;
        this.user = b.user;
        this.password = b.password;
        this.poolSize = b.poolSize;
        this.permits = new Semaphore(b.poolSize, true);
        this.idle = new ArrayBlockingQueue<>(b.poolSize);
        this.acquireTimeoutMs = b.acquireTimeoutMs;
    }

    public static Builder builder() {
        return new Builder();
    }

    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
        return statement(tx -> tx.query(sql, mapper, params));
    }

    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
        return statement(tx -> tx.queryOne(sql, mapper, params));
    }

    public int update(String sql, Object... params) {
        return statement(tx -> tx.update(sql, params));
    }

    /**
     * One statement: in the current transaction, or on its own in autocommit mode. A single
     * statement is atomic by itself, so wrapping it in BEGIN and COMMIT would only add a round trip.
     */
    private <T> T statement(Function<Tx, T> work) {
        if (current.isBound()) {
            return work.apply(current.get());
        }
        Connection connection = acquire();
        boolean healthy = true;
        try {
            connection.setAutoCommit(true);
            return work.apply(new ConnectionTx(connection));
        } catch (SQLException e) {
            healthy = false;
            throw new DataException("Cannot use the database connection: " + e.getMessage(), e);
        } catch (DataException e) {
            // Connection errors (SQL state class 08) mean this connection is done; other errors don't.
            healthy = e.sqlState() == null || !e.sqlState().startsWith("08");
            throw e;
        } finally {
            release(connection, healthy);
        }
    }

    /** Runs work in one transaction, or the current one: commits on return, rolls back on any exception. */
    public <T> T inTransaction(Function<Tx, T> work) {
        return inTransaction(() -> work.apply(current.get()));
    }

    /** Whether a transaction on this Db is open on the current thread. */
    public boolean inTransaction() {
        return current.isBound();
    }

    @Override
    public <T, X extends Throwable> T inTransaction(Transactions.Work<T, X> work) throws X {
        if (current.isBound()) {
            return work.run();
        }
        Connection connection = acquire();
        try {
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            release(connection, false);
            throw new DataException("Cannot start a transaction: " + e.getMessage(), e);
        }
        T result;
        ConnectionTx tx = new ConnectionTx(connection);
        try {
            result = ScopedValue.where(current, tx).call(work::run);
        } catch (Throwable failure) {
            rollback(connection);
            release(connection, true);
            throw failure;
        }
        try {
            connection.commit();
        } catch (SQLException e) {
            rollback(connection);
            release(connection, false);
            throw new DataException("Commit failed, so the transaction was rolled back: " + e.getMessage(), e);
        }
        release(connection, true);
        for (Runnable action : tx.afterCommit()) {
            try {
                action.run();
            } catch (RuntimeException e) {
                System.getLogger(Db.class.getName()).log(System.Logger.Level.ERROR,
                    "An action to run after a commit failed; the commit stands.", e);
            }
        }
        return result;
    }

    @Override
    public void afterCommit(Runnable action) {
        if (current.isBound()) {
            current.get().afterCommit().add(action);
        } else {
            action.run();
        }
    }

    /**
     * Named {@code db} in {@code /health}: up when a pooled connection answers within 2 seconds.
     *
     * @return the check's name
     */
    @Override
    public String name() {
        return "db";
    }

    /**
     * Borrows a connection and asks the driver whether it's valid. A full pool that frees no
     * connection in time reports down too, since requests would wait the same way.
     *
     * @return up with the pool's use, or down with the reason
     */
    @Override
    public Health check() {
        Connection connection = acquire();
        boolean valid = false;
        try {
            valid = connection.isValid(2);
        } catch (SQLException e) {
            return Health.down("connection check failed: " + e.getMessage());
        } finally {
            release(connection, valid);
        }
        int inUse = poolSize - permits.availablePermits();
        return valid
            ? Health.up().with("pool", inUse + "/" + poolSize + " in use")
            : Health.down("the database didn't answer within 2 s");
    }

    private Connection acquire() {
        try {
            if (!permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new DataException("No database connection free after " + acquireTimeoutMs
                    + " ms. Raise db.pool-size or shorten transactions.", null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DataException("Interrupted while waiting for a connection", e);
        }
        Pooled pooled = idle.poll();
        try {
            // Checking costs a round trip, so like HikariCP, trust a connection used moments ago.
            if (pooled != null && (System.nanoTime() - pooled.releasedAt() < TRUST_RECENT_NANOS || pooled.connection().isValid(1))) {
                return pooled.connection();
            }
            if (pooled != null) {
                closeQuietly(pooled.connection());
            }
            return DriverManager.getConnection(url, user, password);
        } catch (SQLException e) {
            permits.release();
            throw new DataException("Cannot connect to " + url + ": " + e.getMessage(), e);
        }
    }

    private void release(Connection connection, boolean healthy) {
        try {
            if (healthy && !connection.isClosed() && idle.offer(new Pooled(connection, System.nanoTime()))) {
                return;
            }
            connection.close();
        } catch (SQLException ignored) {
            // Closing a broken connection; nothing to do.
        } finally {
            permits.release();
        }
    }

    private static void rollback(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // The original failure is what matters.
        }
    }

    /** How long after its last use a pooled connection is handed out without checking it. */
    private static final long TRUST_RECENT_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    /** An idle connection and when it was returned. */
    private record Pooled(Connection connection, long releasedAt) {
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException ignored) {
            // Already broken.
        }
    }

    private static Object arrayElement(Object value) {
        return value instanceof Enum<?> e ? e.name() : value;
    }

    @Override
    public void onStop() {
        close();
    }

    @Override
    public void close() {
        Pooled p;
        while ((p = idle.poll()) != null) {
            try {
                p.connection().close();
            } catch (SQLException ignored) {
                // Shutting down.
            }
        }
    }

    private record ConnectionTx(Connection connection, List<Runnable> afterCommit) implements Tx {

        ConnectionTx(Connection connection) {
            this(connection, new ArrayList<>());
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
            long started = System.nanoTime();
            try (PreparedStatement statement = prepare(sql, params); ResultSet rows = statement.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rows.next()) {
                    out.add(mapper.map(rows));
                }
                dev.blackmarlin.core.query.QueryLog.record(sql, System.nanoTime() - started, out.size());
                return out;
            } catch (SQLException e) {
                dev.blackmarlin.core.query.QueryLog.record(sql, System.nanoTime() - started, -1);
                throw new DataException("Query failed: " + sql + ": " + e.getMessage(), e);
            }
        }

        @Override
        public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
            List<T> rows = query(sql, mapper, params);
            if (rows.size() > 1) {
                throw new DataException("Expected at most one row but got " + rows.size() + ": " + sql, null);
            }
            return rows.stream().findFirst();
        }

        @Override
        public int update(String sql, Object... params) {
            long started = System.nanoTime();
            try (PreparedStatement statement = prepare(sql, params)) {
                int rows = statement.executeUpdate();
                dev.blackmarlin.core.query.QueryLog.record(sql, System.nanoTime() - started, rows);
                return rows;
            } catch (SQLException e) {
                dev.blackmarlin.core.query.QueryLog.record(sql, System.nanoTime() - started, -1);
                throw new DataException("Update failed: " + sql + ": " + e.getMessage(), e);
            }
        }

        private PreparedStatement prepare(String sql, Object... params) throws SQLException {
            PreparedStatement statement = connection.prepareStatement(sql);
            for (int i = 0; i < params.length; i++) {
                bind(statement, i + 1, params[i]);
            }
            return statement;
        }

        /** Binds what the driver takes as is, plus Instants, enums, arrays and JSON. */
        private void bind(PreparedStatement statement, int index, Object value) throws SQLException {
            switch (value) {
                case java.time.Instant instant -> statement.setObject(index, instant.atOffset(java.time.ZoneOffset.UTC));
                case Enum<?> constant -> statement.setString(index, constant.name());
                case Sql.ArrayValue array when array.values() == null -> statement.setNull(index, java.sql.Types.ARRAY);
                case Sql.ArrayValue array -> statement.setArray(index,
                    connection.createArrayOf(array.type(), array.values().stream().map(Db::arrayElement).toArray()));
                case Sql.JsonValue json when json.json() == null -> statement.setNull(index, java.sql.Types.OTHER);
                case Sql.JsonValue json -> statement.setObject(index, json.json(), java.sql.Types.OTHER);
                case null, default -> statement.setObject(index, value);
            }
        }
    }

    /** Fluent builder. {@link #build()} checks the settings. */
    public static final class Builder {
        private String url;
        private String user;
        private String password;
        private int poolSize = 10;
        private long acquireTimeoutMs = 5_000;

        public Builder url(String url) {
            this.url = url;
            return this;
        }

        public Builder user(String user) {
            this.user = user;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder poolSize(int poolSize) {
            this.poolSize = poolSize;
            return this;
        }

        public Builder acquireTimeoutMs(long millis) {
            this.acquireTimeoutMs = millis;
            return this;
        }

        /** Reads DB_URL, DB_USER and DB_PASSWORD from the environment. */
        public Builder fromEnv() {
            url = System.getenv().getOrDefault("DB_URL", url);
            user = System.getenv().getOrDefault("DB_USER", user);
            password = System.getenv().getOrDefault("DB_PASSWORD", password);
            return this;
        }

        /** Reads {@code <prefix>.url}, {@code .user}, {@code .password} and {@code .pool-size} from config. */
        public Builder fromConfig(Config config, String prefix) {
            config.get(prefix + ".url").ifPresent(v -> url = v);
            config.get(prefix + ".user").ifPresent(v -> user = v);
            config.get(prefix + ".password").ifPresent(v -> password = v);
            poolSize = config.getInt(prefix + ".pool-size", poolSize);
            return this;
        }

        public Db build() {
            if (url == null || url.isBlank()) {
                throw new IllegalStateException("Db needs a url: call url(...), set db.url, or set DB_URL."
                    + " In dev mode, Dev Services starts PostgreSQL when no url is set (planned).");
            }
            if (poolSize < 1) {
                throw new IllegalStateException("Db poolSize must be at least 1, but is " + poolSize);
            }
            return new Db(this);
        }
    }
}
