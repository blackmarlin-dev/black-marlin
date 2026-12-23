package dev.blackmarlin.mongo;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.ClientSession;
import com.mongodb.client.model.CreateCollectionOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ValidationOptions;
import dev.blackmarlin.core.tx.Transactions;
import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.bson.codecs.Codec;
import org.bson.codecs.configuration.CodecRegistries;

/** The application's MongoDB client. Calls block on the request's virtual thread. */
public final class Mongo implements Lifecycle, Transactions, HealthCheck, AutoCloseable {
    private final MongoClient client;
    private final String database;
    private final boolean applyCollections;
    private final Map<Class<?>, Codec<?>> codecs = new ConcurrentHashMap<>();
    /** The database with every registered codec; rebuilt only when a codec is registered. */
    private volatile MongoDatabase withCodecs;
    /** Set once the server has answered as a replica set, so transactions don't ask again. */
    private volatile boolean transactionsVerified;
    private final Map<String, Declared> declared = new ConcurrentHashMap<>();
    private final java.util.Set<String> applied = ConcurrentHashMap.newKeySet();
    private final ScopedValue<Tx> current = ScopedValue.newInstance();
    /** The keys of @Encrypt fields, or null when none are set. */
    private final dev.blackmarlin.security.Encryptor encryptor;

    private static final class Tx {
        private final ClientSession session;
        private final List<Runnable> afterCommit = new ArrayList<>();
        private Tx(ClientSession session) { this.session = session; }
    }

    private Mongo(MongoClient client, String database, boolean applyCollections, dev.blackmarlin.security.Encryptor encryptor) {
        this.client = java.util.Objects.requireNonNull(client);
        this.encryptor = encryptor;
        if (database == null || database.isBlank()) {
            throw new IllegalArgumentException("Set mongo.database to the database name.");
        }
        this.database = database;
        this.applyCollections = applyCollections;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Use a client created by the application. Closing this object closes the client. */
    public static Mongo of(MongoClient client, String database) {
        return new Mongo(client, database, true, null);
    }

    /**
     * {@link #of(MongoClient, String)}, with the keys of {@link Encrypt @Encrypt} fields.
     *
     * @param client    the client; closing this object closes it
     * @param database  the database name
     * @param encryptor the keys, such as {@code Encryptor.require(config)}
     * @return the Mongo
     */
    public static Mongo of(MongoClient client, String database, dev.blackmarlin.security.Encryptor encryptor) {
        return new Mongo(client, database, true, java.util.Objects.requireNonNull(encryptor));
    }

    /**
     * The keys of {@link Encrypt @Encrypt} fields: {@code marlin.encryption} when built from
     * config.
     *
     * @return the keys, or empty when none are set
     */
    public java.util.Optional<dev.blackmarlin.security.Encryptor> encryptor() {
        return java.util.Optional.ofNullable(encryptor);
    }

    /**
     * Runs {@code work} with this Mongo's keys bound, so {@link MongoEncryption}'s helpers and
     * generated codecs can encrypt in it. Generated repositories, change listeners and migrations
     * do this already; use it for a batch job such as {@link MongoEncryption#reencrypt}.
     *
     * @param work the work
     * @return what it returns
     */
    public <R> R withKeys(java.util.function.Supplier<R> work) {
        return MongoEncryption.with(encryptor, work);
    }

    public MongoDatabase database() {
        MongoDatabase db = withCodecs;
        if (db == null) {
            List<Codec<?>> registered = new ArrayList<>(codecs.values());
            var defaults = MongoClientSettings.getDefaultCodecRegistry();
            var registry = registered.isEmpty() ? defaults : CodecRegistries.fromRegistries(
                CodecRegistries.fromCodecs(registered), defaults);
            db = client.getDatabase(database).withCodecRegistry(registry);
            withCodecs = db;
        }
        return db;
    }

    /**
     * The session of the transaction running on this thread, or null outside one. Pass it to raw
     * driver calls ({@code collection.insertOne(mongo.session(), document)}) so they're part of the
     * {@code @Transactional} method's transaction; generated repositories do this already.
     */
    public ClientSession session() { return current.isBound() ? current.get().session : null; }

    /**
     * Verify at provider construction that this server supports multi-document transactions. The
     * answer is kept, so later transactions don't ask the server again.
     */
    @Override
    public void verifyAvailable() {
        if (transactionsVerified) {
            return;
        }
        try {
            Document hello = database().runCommand(new Document("hello", 1));
            if (!hello.containsKey("setName")) {
                throw new IllegalStateException("MongoDB @Transactional methods need a replica set. Configure a one-node replica set, "+
                    "for example with `marlin add mongo`, or remove @Transactional from this provider.");
            }
            transactionsVerified = true;
        } catch (com.mongodb.MongoException e) {
            throw new IllegalStateException("Couldn't verify MongoDB transaction support. Check mongo.url and use a replica set, "+
                "for example with `marlin add mongo`.", e);
        }
    }

    @Override
    public <T, X extends Throwable> T inTransaction(Transactions.Work<T, X> work) throws X {
        if (current.isBound()) return work.run();
        verifyAvailable();
        try (ClientSession session = client.startSession()) {
            session.startTransaction();
            Tx tx = new Tx(session);
            T result;
            try {
                result = ScopedValue.where(current, tx).call(work::run);
            } catch (Throwable failure) {
                try { session.abortTransaction(); }
                catch (RuntimeException abortFailure) { failure.addSuppressed(abortFailure); }
                throw failure;
            }
            session.commitTransaction();
            for (Runnable action : tx.afterCommit) {
                try { action.run(); }
                catch (RuntimeException e) {
                    System.getLogger(Mongo.class.getName()).log(System.Logger.Level.ERROR,
                        "An action to run after a MongoDB transaction commit failed; the commit stands.", e);
                }
            }
            return result;
        } catch (com.mongodb.MongoException e) {
            throw new IllegalStateException("MongoDB transaction failed: " + e.getMessage(), e);
        }
    }

    @Override public boolean active() { return current.isBound(); }

    @Override
    public void afterCommit(Runnable action) {
        if (current.isBound()) current.get().afterCommit.add(action);
        else action.run();
    }

    /** Register a generated codec for typed driver collections as well as repositories. */
    public void register(Codec<?> codec) {
        if (codecs.putIfAbsent(codec.getEncoderClass(), codec) == null) {
            withCodecs = null;
        }
    }

    public <T> MongoCollection<T> collection(String name, Class<T> type) {
        return database().getCollection(name, type);
    }

    /**
     * Declares a collection's generated validator and indexes. Called by generated repositories
     * while the app is wired; nothing is sent to MongoDB yet, so migrations can run first (see
     * {@link #applyCollections}). A second declaration of the same collection must agree.
     */
    public void prepare(String name, Document schema, List<IndexSpec> indexes) {
        Declared declared = new Declared(schema, List.copyOf(indexes), schema.toJson() + indexes);
        Declared previous = this.declared.putIfAbsent(name, declared);
        if (previous != null && !previous.definition().equals(declared.definition())) {
            throw new IllegalStateException("Two document schemas declare collection " + name + ". Use one record per collection.");
        }
    }

    /**
     * Applies every declared validator and index that hasn't been applied yet. The app runs it
     * after MongoDB migrations and before it listens, so a migration can fix data (such as
     * duplicates) before a new unique index is built. With {@code mongo.collections.apply: false}
     * it applies nothing and logs what it skipped.
     */
    public void applyCollections() {
        if (!applyCollections) {
            if (!declared.isEmpty()) {
                System.getLogger(Mongo.class.getName()).log(System.Logger.Level.INFO,
                    "mongo.collections.apply is false, so the validators and indexes of " + String.join(", ",
                        new java.util.TreeSet<>(declared.keySet())) + " weren't applied. Apply them with a user "
                        + "that has the dbAdmin role, or set mongo.collections.apply: true once this app's user has it.");
            }
            return;
        }
        for (String name : List.copyOf(declared.keySet())) {
            ensureApplied(name);
        }
    }

    /** Applies one declared collection's validator and indexes, once. Repositories call it before their first use. */
    void ensureApplied(String name) {
        if (!applyCollections || applied.contains(name)) {
            return;
        }
        Declared declaration = declared.get(name);
        if (declaration == null) {
            return;
        }
        synchronized (applied) {
            if (applied.contains(name)) {
                return;
            }
            apply(name, declaration);
            applied.add(name);
        }
    }

    private void apply(String name, Declared declaration) {
        MongoDatabase db = database();
        Document validator = new Document("$jsonSchema", declaration.schema());
        try {
            db.createCollection(name, new CreateCollectionOptions().validationOptions(
                new ValidationOptions().validator(validator)));
        } catch (MongoCommandException e) {
            if (e.getErrorCode() != 48) { // NamespaceExists
                throw e;
            }
            db.runCommand(new Document("collMod", name).append("validator", validator));
        }
        for (IndexSpec index : declaration.indexes()) {
            IndexOptions options = new IndexOptions().unique(index.unique());
            if (!index.name().isEmpty()) {
                options.name(index.name());
            }
            if (!index.partial().isEmpty()) {
                options.partialFilterExpression(Document.parse(index.partial()));
            }
            if (index.expiry() != null) {
                options.expireAfter(index.expiry().toSeconds(), TimeUnit.SECONDS);
            }
            try {
                db.getCollection(name).createIndex(index.keys(), options);
            } catch (com.mongodb.MongoException e) {
                if (e.getCode() == 11000) {
                    throw new IllegalStateException("Collection " + name + " has duplicate values, so unique index "
                        + (index.name().isEmpty() ? index.keys().toJson() : index.name()) + " can't be built. Remove the"
                        + " duplicates in a numbered @Migration (it runs before indexes are built), then start again.", e);
                }
                throw e;
            }
        }
    }

    private record Declared(Document schema, List<IndexSpec> indexes, String definition) {
    }

    @Override
    public Health check() {
        database().runCommand(new Document("ping", 1));
        return Health.up();
    }

    @Override
    public void onStop() {
        close();
    }

    @Override
    public void close() {
        client.close();
    }

    public static final class Builder {
        private String url = "mongodb://localhost:27017";
        private String database;
        private boolean applyCollections = true;
        private dev.blackmarlin.security.Encryptor encryptor;

        public Builder url(String url) {
            this.url = java.util.Objects.requireNonNull(url);
            return this;
        }

        public Builder database(String database) {
            this.database = database;
            return this;
        }

        /**
         * Create collections, apply their generated validators and build their indexes at startup
         * (the default). Turn it off when the app's database user can't run createCollection,
         * collMod or createIndexes, and an administrator applies them instead.
         */
        public Builder applyCollections(boolean apply) {
            this.applyCollections = apply;
            return this;
        }

        /**
         * The keys of {@link Encrypt @Encrypt} fields; {@link #fromConfig} reads them from
         * {@code marlin.encryption}.
         */
        public Builder encryptor(dev.blackmarlin.security.Encryptor encryptor) {
            this.encryptor = encryptor;
            return this;
        }

        /**
         * Read mongo.url, mongo.database, mongo.collections.apply and the keys in
         * marlin.encryption (random ones in the test profile).
         */
        public Builder fromConfig(Config config) {
            url = config.getString("mongo.url", url);
            database = config.getString("mongo.database", database);
            applyCollections = config.getBoolean("mongo.collections.apply", applyCollections);
            dev.blackmarlin.security.Encryptor.fromConfig(config).ifPresent(keys -> encryptor = keys);
            return this;
        }

        public Mongo build() {
            if (database == null || database.isBlank()) {
                throw new IllegalStateException("Set mongo.database to the database name before building Mongo.");
            }
            return new Mongo(MongoClients.create(url), database, applyCollections, encryptor);
        }
    }
}
