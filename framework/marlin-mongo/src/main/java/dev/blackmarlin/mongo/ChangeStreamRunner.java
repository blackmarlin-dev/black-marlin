package dev.blackmarlin.mongo;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoChangeStreamCursor;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import com.mongodb.client.model.changestream.ChangeStreamDocument;
import com.mongodb.client.model.changestream.FullDocument;
import com.mongodb.client.model.changestream.OperationType;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.bson.BsonDocument;
import org.bson.BsonDocumentReader;
import org.bson.BsonTimestamp;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.DocumentCodec;
import org.bson.conversions.Bson;

/**
 * Runs the app's {@link OnChange} listeners: one virtual thread each, following its collection's
 * change stream. {@code MongoChangeFeature} starts it before the app listens and stops it on
 * shutdown.
 *
 * <p>Each listener's position (the change stream's resume token) is saved in
 * {@code marlin_change_streams} after its method returns, so after a restart it resumes there and a
 * change can arrive more than once. The same document holds a lease: one instance of the app runs a
 * listener while it renews the lease, and another takes over once it lapses.
 */
public final class ChangeStreamRunner implements AutoCloseable {

    /** Where each listener's position and lease are kept, by listener name. */
    public static final String STATE = "marlin_change_streams";
    private static final System.Logger LOG = System.getLogger(ChangeStreamRunner.class.getName());
    private static final DocumentCodec DOCUMENTS = new DocumentCodec();
    /** How long a read waits for a change before the loop checks its lease and whether to stop. */
    private static final long WAIT_MS = 500;

    private final Mongo mongo;
    private final List<ChangeStreams.Definition<?>> listeners;
    private final Duration lease;
    private final String owner;
    private final List<Thread> threads = new ArrayList<>();
    /** Listeners with a position: saved, or deliberately started again from now. */
    private final Set<String> positioned = ConcurrentHashMap.newKeySet();
    /** When the runner started: where a listener with no saved position begins, so it misses nothing written after. */
    private volatile BsonTimestamp startedAt;
    private volatile boolean stopped;

    /**
     * @param lease how long an instance holds a listener without renewing; it renews at a third of it
     */
    public ChangeStreamRunner(Mongo mongo, List<ChangeStreams.Definition<?>> listeners, Duration lease) {
        this.mongo = mongo;
        this.listeners = List.copyOf(listeners);
        this.lease = lease;
        this.owner = ManagementFactory.getRuntimeMXBean().getName() + "/" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Starts one thread per listener. Fails when the server isn't a replica set, which change
     * streams need. A listener without a saved position begins at this call, so
     * {@code MongoChangeFeature} calls it before the app takes requests.
     */
    public synchronized void start() {
        if (listeners.isEmpty()) {
            return;
        }
        Document hello = mongo.database().runCommand(new Document("hello", 1));
        if (!hello.containsKey("setName")) {
            ChangeStreams.Definition<?> first = listeners.getFirst();
            throw new IllegalStateException(first.name() + " is an @OnChange listener, and change streams need a replica set."
                + " Run MongoDB as a one-node replica set (marlin add docker sets one up), or set marlin.mongo.changes.enabled: false.");
        }
        startedAt = hello.get("operationTime") instanceof BsonTimestamp time ? time : null;
        for (ChangeStreams.Definition<?> listener : listeners) {
            threads.add(Thread.ofVirtual().name("marlin-change-" + listener.name()).start(() -> run(listener)));
        }
    }

    /** Stops the listeners, waits briefly for them and gives up their leases, so another instance takes over at once. */
    @Override
    public synchronized void close() {
        stopped = true;
        for (Thread thread : threads) {
            try {
                thread.join(Duration.ofMillis(WAIT_MS * 4));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        threads.clear();
    }

    private MongoCollection<Document> state() {
        return mongo.database().getCollection(STATE);
    }

    private <T> void run(ChangeStreams.Definition<T> listener) {
        long backoff = 1_000;
        while (!stopped) {
            try {
                if (!acquire(listener.name())) {
                    sleep(lease.toMillis() / 3);
                    continue;
                }
                follow(listener);
                backoff = 1_000;
            } catch (MongoException e) {
                if (stopped) {
                    break;
                }
                LOG.log(System.Logger.Level.WARNING, "The change stream for " + listener.name() + " stopped (" + e.getMessage()
                    + "). It starts again from its saved position in " + backoff / 1000 + " s.");
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30_000);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "The change stream for " + listener.name() + " failed; it starts again in "
                    + backoff / 1000 + " s.", e);
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30_000);
            }
        }
        release(listener.name());
    }

    /** Takes the listener's lease when it's free, lapsed or already this instance's. */
    boolean acquire(String name) {
        Date now = new Date();
        Bson free = Filters.and(Filters.eq("_id", name), Filters.or(Filters.eq("owner", owner), Filters.eq("owner", null),
            Filters.lt("leaseUntil", now)));
        try {
            state().updateOne(free, Updates.combine(Updates.set("owner", owner), Updates.set("leaseUntil", until())),
                new UpdateOptions().upsert(true));
            return true;
        } catch (MongoWriteException e) {
            if (e.getError().getCode() == 11000) {
                return false; // Another instance holds it: the upsert's insert met its document.
            }
            throw e;
        }
    }

    private void release(String name) {
        try {
            state().updateOne(Filters.and(Filters.eq("_id", name), Filters.eq("owner", owner)),
                Updates.combine(Updates.set("owner", null), Updates.set("leaseUntil", new Date(0))));
        } catch (MongoException e) {
            // The lease lapses on its own.
        }
    }

    private Date until() {
        return Date.from(Instant.now().plus(lease));
    }

    /** Saves the position and renews the lease; false when another instance has taken the listener over. */
    private boolean save(String name, BsonDocument token) {
        var update = token == null ? Updates.set("leaseUntil", until())
            : Updates.combine(Updates.set("token", token), Updates.set("savedAt", new Date()), Updates.set("leaseUntil", until()));
        return state().updateOne(Filters.and(Filters.eq("_id", name), Filters.eq("owner", owner)), update).getMatchedCount() == 1;
    }

    private <T> void follow(ChangeStreams.Definition<T> listener) {
        Document saved = state().find(Filters.eq("_id", listener.name())).first();
        BsonDocument token = saved == null ? null : saved.get("token", Document.class) == null ? null
            : saved.get("token", Document.class).toBsonDocument();
        List<String> operations = listener.operations().stream().map(op -> op.name().toLowerCase(java.util.Locale.ROOT)).toList();
        var stream = mongo.database().getCollection(listener.collection())
            .watch(List.of(new Document("$match", new Document("operationType", new Document("$in", operations)))))
            .fullDocument(FullDocument.UPDATE_LOOKUP)
            .maxAwaitTime(WAIT_MS, TimeUnit.MILLISECONDS);
        if (token != null) {
            stream = stream.resumeAfter(token);
            positioned.add(listener.name());
        } else if (!positioned.contains(listener.name()) && startedAt != null) {
            stream = stream.startAtOperationTime(startedAt);
        }
        long renewEvery = lease.toMillis() / 3;
        long renewed = System.currentTimeMillis();
        BsonDocument last = token;
        try (MongoChangeStreamCursor<ChangeStreamDocument<Document>> cursor = stream.cursor()) {
            while (!stopped) {
                ChangeStreamDocument<Document> change = cursor.tryNext();
                if (change != null) {
                    if (change.getOperationType() == OperationType.INVALIDATE) {
                        // The collection was dropped or renamed: the old position can't be resumed.
                        LOG.log(System.Logger.Level.WARNING, "Collection " + listener.collection() + " was dropped or renamed, so "
                            + listener.name() + " starts again from now.");
                        state().updateOne(Filters.eq("_id", listener.name()), Updates.unset("token"));
                        positioned.add(listener.name());
                        return;
                    }
                    deliver(listener, change);
                    last = change.getResumeToken();
                    if (!save(listener.name(), last)) {
                        return;
                    }
                    renewed = System.currentTimeMillis();
                } else {
                    // Nothing for this listener: move its position past what it skipped, and keep the lease.
                    BsonDocument current = cursor.getResumeToken();
                    boolean moved = current != null && !current.equals(last);
                    if (moved || System.currentTimeMillis() - renewed > renewEvery) {
                        if (!save(listener.name(), moved ? current : null)) {
                            return;
                        }
                        if (moved) {
                            last = current;
                        }
                        renewed = System.currentTimeMillis();
                    }
                }
            }
        } catch (MongoCommandException e) {
            // 286: the saved position fell off the oplog; 280: the stream can't continue.
            if (e.getErrorCode() == 286 || e.getErrorCode() == 280) {
                LOG.log(System.Logger.Level.ERROR, listener.name() + "'s saved position is older than the oplog keeps, so changes"
                    + " made while it was stopped are lost and it starts again from now. Give the oplog more room to stop this.");
                state().updateOne(Filters.eq("_id", listener.name()), Updates.unset("token"));
                positioned.add(listener.name());
                return;
            }
            throw e;
        }
    }

    private <T> void deliver(ChangeStreams.Definition<T> listener, ChangeStreamDocument<Document> change) {
        Object id = change.getDocumentKey() == null ? null : listener.mapper().id(value(change.getDocumentKey().get("_id")));
        for (int attempt = 1; ; attempt++) {
            try {
                listener.handler().handle(changeOf(listener, change, id));
                return;
            } catch (Exception e) {
                if (attempt >= listener.attempts() || stopped) {
                    LOG.log(System.Logger.Level.ERROR, listener.name() + " failed on the " + change.getOperationType().getValue()
                        + " of " + listener.collection() + " " + id + " after " + attempt + (attempt == 1 ? " try" : " tries")
                        + ", so that change was skipped. Fix the method; to run it again, repeat the change.", e);
                    return;
                }
                sleep(Math.min(1_000L << (attempt - 1), 30_000));
            }
        }
    }

    private <T> DocumentChange<T> changeOf(ChangeStreams.Definition<T> listener, ChangeStreamDocument<Document> change, Object id) {
        DocumentChange.Operation operation = switch (change.getOperationType()) {
            case INSERT -> DocumentChange.Operation.INSERT;
            case UPDATE -> DocumentChange.Operation.UPDATE;
            case REPLACE -> DocumentChange.Operation.REPLACE;
            default -> DocumentChange.Operation.DELETE;
        };
        Document full = change.getFullDocument();
        // With the Mongo's keys bound, so @Encrypt fields decrypt.
        T document = full == null ? null : mongo.withKeys(() -> listener.mapper().fromDocument(full, references(listener.mapper(), full)));
        List<String> changed = new ArrayList<>();
        if (change.getUpdateDescription() != null) {
            if (change.getUpdateDescription().getUpdatedFields() != null) {
                changed.addAll(change.getUpdateDescription().getUpdatedFields().keySet());
            }
            if (change.getUpdateDescription().getRemovedFields() != null) {
                changed.addAll(change.getUpdateDescription().getRemovedFields());
            }
        }
        Instant at = change.getWallTime() != null ? Instant.ofEpochMilli(change.getWallTime().getValue())
            : change.getClusterTime() != null ? Instant.ofEpochSecond(change.getClusterTime().getTime()) : Instant.now();
        return new DocumentChange<>(operation, id, document, changed, at);
    }

    /** Loads each @Ref by id, as a repository read does, skipping soft-deleted targets. */
    private Map<String, Object> references(DocumentMapper<?> mapper, Document document) {
        Map<String, Object> out = new HashMap<>();
        for (ReferenceSpec reference : mapper.references()) {
            Object target = document.get(reference.stored());
            if (target == null) {
                continue;
            }
            List<Bson> filters = new ArrayList<>(List.of(Filters.eq("_id", target)));
            reference.field(DocumentField.Kind.DELETED_AT).ifPresent(deleted -> filters.add(Filters.eq(deleted.stored(), null)));
            Document found = mongo.database().getCollection(reference.collection()).find(Filters.and(filters)).first();
            out.put(reference.component(), found == null ? null : reference.mapper().fromDocument(found));
        }
        return out;
    }

    /** A BSON value as the driver reads it into a Document: an ObjectId, String, Integer, ... */
    private static Object value(BsonValue value) {
        BsonDocument wrapper = new BsonDocument("v", value);
        return DOCUMENTS.decode(new BsonDocumentReader(wrapper), DecoderContext.builder().build()).get("v");
    }

    private void sleep(long millis) {
        long end = System.currentTimeMillis() + millis;
        while (!stopped && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(Math.min(WAIT_MS, Math.max(1, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
