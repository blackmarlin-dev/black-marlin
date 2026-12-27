package dev.blackmarlin.data;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigChange;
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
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
public final class Db implements Lifecycle, AutoCloseable, Transactions, HealthCheck, dev.blackmarlin.core.metrics.MetricsSource {

    private final String url;
    // Postgres' driver: JSON and nulls are bound with their types (PgTypes).
    private final boolean postgres;
    // Swapped when the credentials rotate; connections opened before keep working until returned.
    private volatile Login login;
    private final Map<Connection, Integer> generations = new ConcurrentHashMap<>();
    private final Semaphore permits;
    private final int poolSize;
    private final BlockingQueue<Pooled> idle;
    private final long acquireTimeoutMs;
    /** The transaction open on this thread, for this Db. */
    private final ScopedValue<ConnectionTx> current = ScopedValue.newInstance();
    // The keys of @Encrypt columns; swapped when marlin.encryption changes.
    private volatile Encryption encryption;
    // How long callers waited for a connection; set when the app registers metrics.
    private volatile dev.blackmarlin.core.metrics.Timer acquireTimer;

    private Db(Builder b) {
        this.url = b.url;
        this.postgres = b.url != null && b.url.startsWith("jdbc:postgresql:");
        this.login = new Login(b.user, b.password, 0);
        this.poolSize = b.poolSize;
        this.permits = new Semaphore(b.poolSize, true);
        this.idle = new ArrayBlockingQueue<>(b.poolSize);
        this.acquireTimeoutMs = b.acquireTimeoutMs;
        this.encryption = b.encryption;
    }

    /**
     * The keys of {@link Encrypt @Encrypt} columns.
     *
     * @return the keys, or empty when {@code marlin.encryption} sets none
     */
    public Optional<Encryption> encryption() {
        return Optional.ofNullable(encryption);
    }

    /**
     * Fails unless this Db has encryption keys; generated repositories of entities with
     * {@code @Encrypt} components call it, so a missing key stops startup.
     *
     * @param entity the entity's name
     * @throws dev.blackmarlin.core.config.ConfigException naming how to make a key
     */
    public void requireEncryption(String entity) {
        if (encryption == null) {
            throw Encryption.missing(entity);
        }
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
            return work.apply(new ConnectionTx(connection, this));
        } catch (SQLException e) {
            healthy = false;
            throw new DataException("Cannot use the database connection: " + e.getMessage(), e);
        } catch (DataException e) {
            // A connection error (SQL state class 08) or a server that ended it (57P01, shutting down)
            // means this connection is done; other errors don't.
            healthy = !e.unavailable();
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
        ConnectionTx tx = new ConnectionTx(connection, this);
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
    public boolean active() {
        return current.isBound();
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
        dev.blackmarlin.core.metrics.Timer waited = acquireTimer;
        long asked = waited == null ? 0 : System.nanoTime();
        try {
            boolean got = permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
            if (waited != null) {
                waited.recordNanos(System.nanoTime() - asked);
            }
            if (!got) {
                throw new DataException("No database connection free after " + acquireTimeoutMs
                    + " ms. Raise db.pool-size or shorten transactions.", null, true);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DataException("Interrupted while waiting for a connection", e);
        }
        Pooled pooled = idle.poll();
        try {
            // Checking costs a round trip, so like HikariCP, trust a connection used moments ago.
            Login now = login;
            if (pooled != null && current(pooled.connection(), now)
                && (System.nanoTime() - pooled.releasedAt() < TRUST_RECENT_NANOS || pooled.connection().isValid(1))) {
                return pooled.connection();
            }
            if (pooled != null) {
                closeQuietly(pooled.connection());
            }
            Connection connection = DriverManager.getConnection(url, now.user(), now.password());
            generations.put(connection, now.generation());
            return connection;
        } catch (SQLException e) {
            permits.release();
            throw new DataException("Cannot connect to " + url + ": " + e.getMessage(), e);
        }
    }

    /**
     * A connection outside the pool, with the current credentials, for the Dev UI's console: its
     * queries never take a connection requests need. The caller closes it.
     */
    Connection connectAlone() throws SQLException {
        Login now = login;
        return DriverManager.getConnection(url, now.user(), now.password());
    }

    private void release(Connection connection, boolean healthy) {
        try {
            if (healthy && current(connection, login) && !connection.isClosed() && idle.offer(new Pooled(connection, System.nanoTime()))) {
                return;
            }
            generations.remove(connection);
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
    public void registerMetrics(dev.blackmarlin.core.metrics.Metrics metrics) {
        String pool = poolName(url);
        metrics.gauge("db.pool.size", "The most connections the pool opens (db.pool-size)", "", () -> poolSize, "pool", pool);
        metrics.gauge("db.pool.active", "Connections in use", "", () -> poolSize - permits.availablePermits(), "pool", pool);
        metrics.gauge("db.pool.idle", "Open connections waiting to be used", "", idle::size, "pool", pool);
        metrics.gauge("db.pool.pending", "Callers waiting for a connection", "", permits::getQueueLength, "pool", pool);
        acquireTimer = metrics.timer("db.pool.wait", "Time spent waiting for a connection", "pool", pool);
    }

    /** The database's name from the JDBC URL, without host, credentials or parameters. */
    static String poolName(String url) {
        String rest = url.startsWith("jdbc:") ? url.substring(5) : url;
        int cut = rest.length();
        for (char c : new char[] {'?', ';'}) {
            int i = rest.indexOf(c);
            if (i >= 0 && i < cut) {
                cut = i;
            }
        }
        rest = rest.substring(0, cut);
        int slash = rest.lastIndexOf('/');
        int colon = rest.lastIndexOf(':');
        String name = rest.substring(Math.max(slash, colon) + 1);
        return name.isBlank() ? "default" : name;
    }

    /** How long after its last use a pooled connection is handed out without checking it. */
    private static final long TRUST_RECENT_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    /** An idle connection and when it was returned. */
    private record Pooled(Connection connection, long releasedAt) {
    }

    /** Opened with the credentials in use now, not ones that were rotated out. */
    private boolean current(Connection connection, Login now) {
        return generations.getOrDefault(connection, -1) == now.generation();
    }

    /** The credentials new connections use, numbered so older connections can be retired. */
    private record Login(String user, String password, int generation) {
    }

    /**
     * Takes rotated credentials: a reload first signs in with them once, and fails without
     * changing anything if the database refuses them. Then new connections use them, idle ones
     * opened with the old credentials close, and ones in use close when they're returned.
     */
    private ConfigChange rotation(String prefix) {
        return new ConfigChange() {
            @Override
            public void check(Config fresh) throws SQLException {
                Login next = next(fresh);
                try (Connection probe = DriverManager.getConnection(url, next.user(), next.password())) {
                    probe.isValid(2);
                } catch (SQLException e) {
                    throw new SQLException("the database at " + url + " refused them (" + e.getMessage() + "). Create the new"
                        + " user or password in the database first, then change " + prefix + ".user and " + prefix + ".password", e);
                }
            }

            @Override
            public void apply(Config fresh) {
                rotate(next(fresh));
            }

            private Login next(Config fresh) {
                return new Login(fresh.get(prefix + ".user").orElse(null), fresh.get(prefix + ".password").orElse(null),
                    login.generation() + 1);
            }
        };
    }

    /**
     * New encryption keys: checked by sealing and opening a value, then used for every value
     * written after. Values already stored decrypt as long as their key is still listed.
     */
    private ConfigChange keyRotation() {
        return new ConfigChange() {
            @Override
            public void check(Config fresh) {
                Encryption next = Encryption.fromConfig(fresh).orElse(null);
                if (next == null && encryption != null) {
                    throw new dev.blackmarlin.core.config.ConfigException(encryption.settings() + " has no keys any more, so"
                        + " encrypted columns couldn't be read. Keep every key until no row uses it");
                }
                if (next != null) {
                    byte[] probe = next.encrypt("probe", "marlin.check");
                    next.decrypt(probe, "marlin.check");
                }
            }

            @Override
            public void apply(Config fresh) {
                Encryption next = Encryption.fromConfig(fresh).orElse(null);
                encryption = next;
                System.getLogger("dev.blackmarlin.data").log(System.Logger.Level.INFO, "Encryption keys changed; new values"
                    + " use " + (next == null ? "none" : next.primary()) + ".");
            }
        };
    }

    private void rotate(Login next) {
        login = next;
        int retired = 0;
        Pooled p;
        List<Pooled> keep = new ArrayList<>();
        while ((p = idle.poll()) != null) {
            if (current(p.connection(), next)) {
                keep.add(p);
            } else {
                generations.remove(p.connection());
                closeQuietly(p.connection());
                retired++;
            }
        }
        keep.forEach(idle::offer);
        System.getLogger("dev.blackmarlin.data").log(System.Logger.Level.INFO, "Database credentials rotated: new connections"
            + " use them; closed " + retired + " idle connection" + (retired == 1 ? "" : "s") + ", and ones in use close when returned.");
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
            generations.remove(p.connection());
            try {
                p.connection().close();
            } catch (SQLException ignored) {
                // Shutting down.
            }
        }
    }

    private record ConnectionTx(Connection connection, List<Runnable> afterCommit, Db db) implements Tx {

        ConnectionTx(Connection connection, Db db) {
            this(connection, new ArrayList<>(), db);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... params) {
            long started = System.nanoTime();
            try (PreparedStatement statement = prepare(sql, params); ResultSet rows = statement.executeQuery()) {
                List<T> out = new ArrayList<>();
                Encryption keys = db.encryption;
                if (keys == null) {
                    while (rows.next()) {
                        out.add(mapper.map(rows));
                    }
                } else {
                    // Generated mappers of @Encrypt columns decrypt with this Db's keys.
                    ScopedValue.where(Encryption.CURRENT, keys).call(() -> {
                        while (rows.next()) {
                            out.add(mapper.map(rows));
                        }
                        return null;
                    });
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

        private Encryption keys(String where) {
            Encryption keys = db.encryption;
            if (keys == null) {
                throw Encryption.missing(where);
            }
            return keys;
        }

        /**
         * Binds what the driver takes as is, plus Instants, enums, arrays, JSON, encrypted values and
         * typed nulls. On Postgres, JSON and nulls with a type are sent with it: a parameter without a
         * type makes the driver describe the statement, and every later run of it on the connection
         * then costs an extra round trip (ADR 0046, phase 4).
         */
        private void bind(PreparedStatement statement, int index, Object value) throws SQLException {
            switch (value) {
                case java.time.Instant instant -> statement.setObject(index, instant.atOffset(java.time.ZoneOffset.UTC));
                case Enum<?> constant -> statement.setString(index, constant.name());
                case Sql.NullValue typed when db.postgres -> PgTypes.bindNull(statement, index, typed.type());
                case Sql.NullValue typed -> statement.setObject(index, null);
                case Sql.ArrayValue array when array.values() == null && db.postgres ->
                    PgTypes.bindNull(statement, index, array.type() + "[]");
                case Sql.ArrayValue array when array.values() == null -> statement.setNull(index, java.sql.Types.ARRAY);
                case Sql.ArrayValue array -> statement.setArray(index,
                    connection.createArrayOf(array.type(), array.values().stream().map(Db::arrayElement).toArray()));
                case Sql.JsonValue json when db.postgres -> statement.setObject(index, PgTypes.object("jsonb", json.json()));
                case Sql.JsonValue json when json.json() == null -> statement.setNull(index, java.sql.Types.OTHER);
                case Sql.JsonValue json -> statement.setObject(index, json.json(), java.sql.Types.OTHER);
                case Sql.EncryptedValue encrypted when encrypted.value() == null -> statement.setNull(index, java.sql.Types.BINARY);
                case Sql.EncryptedValue encrypted -> statement.setBytes(index, keys(encrypted.where()).encrypt(encrypted.value(),
                    encrypted.where()));
                case Sql.IndexValue indexed when indexed.value() == null -> statement.setNull(index, java.sql.Types.BINARY);
                case Sql.IndexValue indexed -> statement.setBytes(index, keys(indexed.where()).index(indexed.value(),
                    indexed.where()));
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
        private Config config;
        private String prefix;
        private Encryption encryption;

        /**
         * The keys of {@code @Encrypt} columns; {@link #fromConfig} reads them from
         * {@code marlin.encryption}.
         *
         * @param encryption the keys
         * @return this builder
         */
        public Builder encryption(Encryption encryption) {
            this.encryption = encryption;
            return this;
        }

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

        /**
         * Reads {@code <prefix>.url}, {@code .user}, {@code .password} and {@code .pool-size} from
         * config. A reload that changes {@code .user} or {@code .password} rotates them without a
         * restart.
         */
        public Builder fromConfig(Config config, String prefix) {
            this.config = config;
            this.prefix = prefix;
            config.get(prefix + ".url").ifPresent(v -> url = v);
            config.get(prefix + ".user").ifPresent(v -> user = v);
            config.get(prefix + ".password").ifPresent(v -> password = v);
            poolSize = config.getInt(prefix + ".pool-size", poolSize);
            Encryption.fromConfig(config).ifPresent(keys -> encryption = keys);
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
            Db db = new Db(this);
            if (config != null) {
                config.watch(List.of(prefix + ".user", prefix + ".password"), db.rotation(prefix));
                config.watch(dev.blackmarlin.security.Encryptor.WATCHED, db.keyRotation());
            }
            return db;
        }
    }
}
