package dev.blackmarlin.data;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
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
 * <p>Blocking calls are fine: requests run on virtual threads. The pool caps open connections;
 * a production pool (HikariCP-class) replaces this one before 1.0.
 */
public final class Db implements Lifecycle, AutoCloseable {

    private final String url;
    private final String user;
    private final String password;
    private final Semaphore permits;
    private final BlockingQueue<Connection> idle;
    private final long acquireTimeoutMs;

    private Db(Builder b) {
        this.url = b.url;
        this.user = b.user;
        this.password = b.password;
        this.permits = new Semaphore(b.poolSize, true);
        this.idle = new ArrayBlockingQueue<>(b.poolSize);
        this.acquireTimeoutMs = b.acquireTimeoutMs;
    }

    public static Builder builder() {
        return new Builder();
    }

    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
        return inTransaction(tx -> tx.query(sql, mapper, params));
    }

    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... params) {
        return inTransaction(tx -> tx.queryOne(sql, mapper, params));
    }

    public int update(String sql, Object... params) {
        return inTransaction(tx -> tx.update(sql, params));
    }

    /** Runs work in one transaction: commits on return, rolls back on any exception. */
    public <T> T inTransaction(Function<Tx, T> work) {
        Connection connection = acquire();
        boolean healthy = true;
        try {
            connection.setAutoCommit(false);
            T result = work.apply(new ConnectionTx(connection));
            connection.commit();
            return result;
        } catch (RuntimeException e) {
            rollback(connection);
            throw e;
        } catch (SQLException e) {
            rollback(connection);
            healthy = false;
            throw new DataException("Transaction failed: " + e.getMessage(), e);
        } finally {
            release(connection, healthy);
        }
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
        Connection pooled = idle.poll();
        try {
            if (pooled != null && pooled.isValid(1)) {
                return pooled;
            }
            return DriverManager.getConnection(url, user, password);
        } catch (SQLException e) {
            permits.release();
            throw new DataException("Cannot connect to " + url + ": " + e.getMessage(), e);
        }
    }

    private void release(Connection connection, boolean healthy) {
        try {
            if (healthy && !connection.isClosed() && idle.offer(connection)) {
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

    @Override
    public void onStop() {
        close();
    }

    @Override
    public void close() {
        Connection c;
        while ((c = idle.poll()) != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // Shutting down.
            }
        }
    }

    private record ConnectionTx(Connection connection) implements Tx {

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
            try (PreparedStatement statement = prepare(sql, params); ResultSet rows = statement.executeQuery()) {
                List<T> out = new ArrayList<>();
                while (rows.next()) {
                    out.add(mapper.map(rows));
                }
                return out;
            } catch (SQLException e) {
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
            try (PreparedStatement statement = prepare(sql, params)) {
                return statement.executeUpdate();
            } catch (SQLException e) {
                throw new DataException("Update failed: " + sql + ": " + e.getMessage(), e);
            }
        }

        private PreparedStatement prepare(String sql, Object... params) throws SQLException {
            PreparedStatement statement = connection.prepareStatement(sql);
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            return statement;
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
