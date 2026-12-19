package dev.blackmarlin.kafka;

import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.metrics.MetricsSource;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * The outbox in Postgres, in the {@code marlin_outbox} table ({@code marlin add kafka} writes its
 * migration). An event published inside a transaction on the same {@link Db} is written in that
 * transaction, so it's sent only if the transaction commits, together with the rows written beside
 * it.
 *
 * <p>One instance at a time relays: each batch runs in a transaction that first takes a Postgres
 * advisory lock, so instances don't send the same rows, and another takes over as soon as the
 * holder's transaction ends. Provide it beside {@link Kafka} so its health check and metrics run:
 *
 * <pre>{@code
 * @Provides
 * static DatabaseOutbox outbox(Db db) {
 *     return new DatabaseOutbox(db);
 * }
 *
 * @Provides
 * static Events events(Config config, DatabaseOutbox outbox) {
 *     return Kafka.builder().fromConfig(config).outbox(outbox).build();
 * }
 * }</pre>
 */
public final class DatabaseOutbox implements Outbox, HealthCheck, MetricsSource {

    /**
     * The Postgres advisory lock the relay holds while it sends a batch: "marlinob" in ASCII, so
     * it won't meet the app's own locks.
     */
    public static final long RELAY_LOCK = 0x6d61726c696e6f62L;

    private static final String COLUMNS = "id, topic, key, headers, payload, added_at, attempts, error, parked_at";

    private final Db db;
    private volatile Stats cached;
    private volatile long cachedAt;

    public DatabaseOutbox(Db db) {
        if (db == null) {
            throw new IllegalArgumentException("new DatabaseOutbox(db): pass the app's Db, the one its transactions use.");
        }
        this.db = db;
    }

    @Override
    public boolean inTransaction() {
        return db.inTransaction();
    }

    @Override
    public void add(NewEvent e) {
        db.update("insert into marlin_outbox (topic, key, headers, payload, added_at) values (?, ?, ?, ?, ?)",
            e.topic(), e.key(), Json.write(e.headers()), e.payload(), e.addedAt());
    }

    @Override
    public void afterCommit(Runnable action) {
        db.afterCommit(action);
    }

    @Override
    public int relay(int limit, Function<List<Entry>, Delivery> send) {
        return db.inTransaction(() -> {
            boolean mine = db.queryOne("select pg_try_advisory_xact_lock(?)", r -> r.getBoolean(1), RELAY_LOCK).orElse(false);
            if (!mine) {
                return 0;
            }
            List<Entry> batch = db.query("select " + COLUMNS + " from marlin_outbox where parked_at is null order by id limit ?",
                DatabaseOutbox::entry, limit);
            if (batch.isEmpty()) {
                return 0;
            }
            Delivery delivery = send.apply(batch);
            if (!delivery.sent().isEmpty()) {
                db.update("delete from marlin_outbox where id = any(?)", Sql.array("bigint", List.copyOf(delivery.sent())));
            }
            Instant now = Instant.now();
            delivery.parked().forEach((id, error) -> db.update(
                "update marlin_outbox set parked_at = ?, error = ?, attempts = attempts + 1 where id = ?", now, error, id));
            delivery.failed().forEach((id, error) -> db.update(
                "update marlin_outbox set error = ?, attempts = attempts + 1 where id = ?", error, id));
            return batch.size();
        });
    }

    @Override
    public Stats stats() {
        long now = System.nanoTime();
        Stats s = cached;
        // Health checks and metric scrapes ask often; one query a second answers them all.
        if (s != null && now - cachedAt < 1_000_000_000L) {
            return s;
        }
        s = db.queryOne("select count(*) filter (where parked_at is null), min(added_at) filter (where parked_at is null),"
            + " count(*) filter (where parked_at is not null) from marlin_outbox",
            r -> {
                Instant oldest = instant(r, 2);
                return new Stats(r.getLong(1),
                    Optional.ofNullable(oldest).map(t -> Duration.between(t, Instant.now())).map(d -> d.isNegative() ? Duration.ZERO : d),
                    r.getLong(3));
            }).orElseThrow();
        cached = s;
        cachedAt = now;
        return s;
    }

    @Override
    public List<Entry> parked(int limit) {
        return db.query("select " + COLUMNS + " from marlin_outbox where parked_at is not null order by id limit ?",
            DatabaseOutbox::entry, limit);
    }

    @Override
    public boolean retry(long id) {
        cached = null;
        return db.update("update marlin_outbox set parked_at = null where id = ? and parked_at is not null", id) == 1;
    }

    @Override
    public boolean remove(long id) {
        cached = null;
        return db.update("delete from marlin_outbox where id = ? and parked_at is not null", id) == 1;
    }

    /**
     * Named {@code outbox} in {@code /health}: up with the waiting events, the oldest one's age in
     * seconds and the parked events. A backlog alone doesn't take the app out of service: keeping
     * events while Kafka is away is what the outbox is for.
     */
    @Override
    public String name() {
        return "outbox";
    }

    @Override
    public Health check() {
        Stats s = stats();
        return Health.up().with("waiting", s.waiting())
            .with("oldestSeconds", s.oldest().map(Duration::toSeconds).orElse(0L))
            .with("parked", s.parked());
    }

    @Override
    public void registerMetrics(Metrics metrics) {
        metrics.gauge("kafka.outbox.waiting", "Events in the outbox waiting to be sent", "", () -> stats().waiting());
        metrics.gauge("kafka.outbox.oldest", "Age of the oldest event waiting in the outbox", "seconds",
            () -> stats().oldest().map(d -> d.toMillis() / 1000.0).orElse(0.0));
        metrics.gauge("kafka.outbox.parked", "Events in the outbox Kafka wouldn't take", "", () -> stats().parked());
    }

    private static Entry entry(ResultSet r) throws SQLException {
        return new Entry(r.getLong(1), r.getString(2), r.getString(3), headers(r.getString(4)), r.getBytes(5), instant(r, 6),
            r.getInt(7), r.getString(8), instant(r, 9));
    }

    private static Map<String, String> headers(String json) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (Json.parse(json) instanceof Map<?, ?> map) {
            map.forEach((k, v) -> headers.put(String.valueOf(k), String.valueOf(v)));
        }
        return headers;
    }

    private static Instant instant(ResultSet r, int column) throws SQLException {
        OffsetDateTime t = r.getObject(column, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }
}
