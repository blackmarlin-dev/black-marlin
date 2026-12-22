package dev.blackmarlin.kafka;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.WriteModel;
import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.metrics.Metrics;
import dev.blackmarlin.core.metrics.MetricsSource;
import dev.blackmarlin.mongo.IndexSpec;
import dev.blackmarlin.mongo.Mongo;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Binary;

/**
 * The outbox in MongoDB, in the {@code marlin_outbox} collection. An event published inside a
 * {@code @Transactional} method on the same {@link Mongo} is written in that transaction, so it's
 * sent only if the transaction commits, together with the documents written beside it. Like every
 * MongoDB transaction, it needs a replica set.
 *
 * <p>One instance at a time relays, while it holds the lease in {@code marlin_outbox_lease}; it
 * renews the lease with each batch and gives it up on shutdown, and another instance takes over
 * once it's free or has lapsed. The relay also numbers the events, so each has the {@code long} id
 * that {@link #retry} and {@link #remove} take. Provide it beside {@link Kafka} so its health
 * check, metrics and shutdown run:
 *
 * <pre>{@code
 * @Provides
 * static MongoOutbox outbox(Mongo mongo) {
 *     return new MongoOutbox(mongo);
 * }
 *
 * @Provides
 * static Events events(Config config, MongoOutbox outbox) {
 *     return Kafka.builder().fromConfig(config).outbox(outbox).build();
 * }
 * }</pre>
 */
public final class MongoOutbox implements Outbox, HealthCheck, MetricsSource, Lifecycle {

    /** Where the events wait. */
    public static final String COLLECTION = "marlin_outbox";
    /** Who relays, until when, and the next event number. */
    public static final String LEASE = "marlin_outbox_lease";
    private static final String RELAY = "relay";

    private final Mongo mongo;
    private final Duration lease;
    private final String owner;
    private volatile Stats cached;
    private volatile long cachedAt;

    /** An outbox whose relay lease lasts 60 seconds, longer than Kafka's default send timeout. */
    public MongoOutbox(Mongo mongo) {
        this(mongo, Duration.ofSeconds(60));
    }

    /**
     * @param lease how long an instance keeps the relay without renewing it; make it longer than
     *              {@code marlin.kafka.send-timeout}, so a slow batch isn't sent twice
     */
    public MongoOutbox(Mongo mongo, Duration lease) {
        if (mongo == null) {
            throw new IllegalArgumentException("new MongoOutbox(mongo): pass the app's Mongo, the one its transactions use.");
        }
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("new MongoOutbox(mongo, lease): the lease must be positive, such as Duration.ofSeconds(60).");
        }
        this.mongo = mongo;
        this.lease = lease;
        this.owner = ManagementFactory.getRuntimeMXBean().getName() + "/" + UUID.randomUUID().toString().substring(0, 8);
        // Created with the app's other collections before it listens, so a transaction doesn't create it.
        mongo.prepare(COLLECTION, schema(), List.of(
            new IndexSpec(new Document("parkedAt", 1).append("_id", 1), "marlin_outbox_waiting", false, "", null),
            new IndexSpec(new Document("seq", 1), "marlin_outbox_seq", true, "{\"seq\": {\"$exists\": true}}", null)));
    }

    private static Document schema() {
        return new Document("bsonType", "object")
            .append("required", List.of("topic", "headers", "payload", "addedAt", "attempts"))
            .append("properties", new Document()
                .append("topic", new Document("bsonType", "string"))
                .append("key", new Document("bsonType", List.of("string", "null")))
                .append("headers", new Document("bsonType", "object"))
                .append("payload", new Document("bsonType", "binData"))
                .append("addedAt", new Document("bsonType", "date"))
                .append("attempts", new Document("bsonType", "int"))
                .append("seq", new Document("bsonType", "long")));
    }

    private MongoCollection<Document> events() {
        return mongo.database().getCollection(COLLECTION);
    }

    private MongoCollection<Document> leases() {
        return mongo.database().getCollection(LEASE);
    }

    @Override
    public boolean inTransaction() {
        return mongo.active();
    }

    @Override
    public void add(NewEvent e) {
        Document headers = new Document();
        e.headers().forEach(headers::append);
        Document event = new Document("topic", e.topic()).append("key", e.key()).append("headers", headers)
            .append("payload", new Binary(e.payload())).append("addedAt", Date.from(e.addedAt())).append("attempts", 0);
        events().insertOne(mongo.session(), event);
    }

    @Override
    public void afterCommit(Runnable action) {
        mongo.afterCommit(action);
    }

    @Override
    public int relay(int limit, Function<List<Entry>, Delivery> send) {
        if (!acquire()) {
            return 0;
        }
        List<Document> batch = events().find(Filters.eq("parkedAt", null)).sort(Sorts.ascending("_id")).limit(limit)
            .into(new ArrayList<>());
        if (batch.isEmpty()) {
            return 0;
        }
        List<Document> unnumbered = batch.stream().filter(d -> d.get("seq") == null).toList();
        if (!unnumbered.isEmpty()) {
            long next = reserve(unnumbered.size());
            if (next < 0) {
                return 0; // Another instance took the lease over.
            }
            List<WriteModel<Document>> numbers = new ArrayList<>();
            for (Document event : unnumbered) {
                event.put("seq", next);
                numbers.add(new UpdateOneModel<>(Filters.eq("_id", event.get("_id")), Updates.set("seq", next++)));
            }
            events().bulkWrite(numbers, new BulkWriteOptions().ordered(false));
        }
        Delivery delivery = send.apply(batch.stream().map(MongoOutbox::entry).toList());
        if (!delivery.sent().isEmpty()) {
            events().deleteMany(Filters.in("seq", delivery.sent()));
        }
        List<WriteModel<Document>> results = new ArrayList<>();
        Date now = new Date();
        delivery.parked().forEach((id, error) -> results.add(new UpdateOneModel<>(Filters.eq("seq", id),
            Updates.combine(Updates.set("parkedAt", now), Updates.set("error", error), Updates.inc("attempts", 1)))));
        delivery.failed().forEach((id, error) -> results.add(new UpdateOneModel<>(Filters.eq("seq", id),
            Updates.combine(Updates.set("error", error), Updates.inc("attempts", 1)))));
        if (!results.isEmpty()) {
            events().bulkWrite(results, new BulkWriteOptions().ordered(false));
        }
        return batch.size();
    }

    /** Takes the relay when it's free, lapsed or already this instance's, and renews it. */
    private boolean acquire() {
        Date now = new Date();
        Bson free = Filters.and(Filters.eq("_id", RELAY), Filters.or(Filters.eq("owner", owner), Filters.eq("owner", null),
            Filters.lt("leaseUntil", now)));
        try {
            leases().updateOne(free, Updates.combine(Updates.set("owner", owner),
                Updates.set("leaseUntil", Date.from(now.toInstant().plus(lease)))), new UpdateOptions().upsert(true));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == 11000) {
                return false; // Another instance holds it: the upsert's insert met its document.
            }
            throw e;
        }
    }

    /** The first of {@code count} new event numbers, or -1 when this instance no longer holds the relay. */
    private long reserve(int count) {
        Document before = leases().findOneAndUpdate(Filters.and(Filters.eq("_id", RELAY), Filters.eq("owner", owner)),
            Updates.inc("next", (long) count), new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE));
        if (before == null) {
            return -1;
        }
        if (before.get("next") instanceof Number n) {
            return n.longValue() + 1;
        }
        // A new lease document: carry on after the numbers events still waiting already have.
        Document highest = events().find(Filters.exists("seq")).sort(Sorts.descending("seq")).projection(Projections.include("seq"))
            .first();
        long base = highest == null ? 0 : ((Number) highest.get("seq")).longValue();
        leases().updateOne(Filters.and(Filters.eq("_id", RELAY), Filters.eq("owner", owner)), Updates.set("next", base + count));
        return base + 1;
    }

    /** Gives the relay up, so another instance takes over at once rather than when the lease lapses. */
    @Override
    public void onStop() {
        try {
            leases().updateOne(Filters.and(Filters.eq("_id", RELAY), Filters.eq("owner", owner)),
                Updates.combine(Updates.set("owner", null), Updates.set("leaseUntil", new Date(0))));
        } catch (RuntimeException e) {
            // The lease lapses on its own.
        }
    }

    @Override
    public Stats stats() {
        long now = System.nanoTime();
        Stats s = cached;
        // Health checks and metric scrapes ask often; one read a second answers them all.
        if (s != null && now - cachedAt < 1_000_000_000L) {
            return s;
        }
        long waiting = events().countDocuments(Filters.eq("parkedAt", null));
        Document first = events().find(Filters.eq("parkedAt", null)).sort(Sorts.ascending("_id"))
            .projection(Projections.include("addedAt")).first();
        Optional<Duration> oldest = Optional.ofNullable(first).map(d -> d.getDate("addedAt"))
            .map(t -> Duration.between(t.toInstant(), Instant.now())).map(d -> d.isNegative() ? Duration.ZERO : d);
        s = new Stats(waiting, oldest, events().countDocuments(Filters.ne("parkedAt", null)));
        cached = s;
        cachedAt = now;
        return s;
    }

    @Override
    public List<Entry> parked(int limit) {
        return events().find(Filters.ne("parkedAt", null)).sort(Sorts.ascending("_id")).limit(limit).into(new ArrayList<>())
            .stream().map(MongoOutbox::entry).toList();
    }

    @Override
    public boolean retry(long id) {
        cached = null;
        return events().updateOne(Filters.and(Filters.eq("seq", id), Filters.ne("parkedAt", null)), Updates.unset("parkedAt"))
            .getMatchedCount() == 1;
    }

    @Override
    public boolean remove(long id) {
        cached = null;
        return events().deleteOne(Filters.and(Filters.eq("seq", id), Filters.ne("parkedAt", null))).getDeletedCount() == 1;
    }

    /** Named {@code outbox} in {@code /health}, as {@link DatabaseOutbox} is. */
    @Override
    public String name() {
        return "outbox";
    }

    @Override
    public Health check() {
        return OutboxReports.health(stats());
    }

    @Override
    public void registerMetrics(Metrics metrics) {
        OutboxReports.register(metrics, this::stats);
    }

    private static Entry entry(Document d) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (d.get("headers") instanceof Document h) {
            h.forEach((k, v) -> headers.put(k, String.valueOf(v)));
        }
        Date parkedAt = d.getDate("parkedAt");
        return new Entry(((Number) d.get("seq")).longValue(), d.getString("topic"), d.getString("key"), headers,
            d.get("payload", Binary.class).getData(), d.getDate("addedAt").toInstant(),
            d.get("attempts") instanceof Number n ? n.intValue() : 0, d.getString("error"),
            parkedAt == null ? null : parkedAt.toInstant());
    }
}
