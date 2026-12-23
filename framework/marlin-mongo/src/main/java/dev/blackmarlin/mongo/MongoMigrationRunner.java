package dev.blackmarlin.mongo;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bson.Document;

/** Applies generated Mongo migrations in order before the application starts listening. */
public final class MongoMigrationRunner {
    public static final String HISTORY_COLLECTION = "marlin_migrations";
    public static final String LOCK_COLLECTION = "marlin_migration_lock";
    private static final Duration LOCK_WAIT = Duration.ofMinutes(2);
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.migrations");

    /** Applies migrations that have not yet been recorded and returns how many ran. */
    public int run(Mongo mongo, List<MongoMigrationDefinition> definitions) {
        List<MongoMigrationDefinition> ordered = ordered(definitions);
        MongoDatabase database = mongo.database();
        if (ordered.isEmpty()) {
            if (database.listCollectionNames().into(new ArrayList<>()).contains(HISTORY_COLLECTION)
                && database.getCollection(HISTORY_COLLECTION).countDocuments() > 0) {
                throw new IllegalStateException("MongoDB has recorded migrations in " + HISTORY_COLLECTION + ", but this"
                    + " build has no migration classes. Restore the applied migration classes before starting.");
            }
            return 0;
        }
        String owner = UUID.randomUUID().toString();
        MongoCollection<Document> lock = database.getCollection(LOCK_COLLECTION);
        acquire(lock, owner);
        try {
            return apply(mongo, database, ordered);
        } finally {
            lock.deleteOne(Filters.eq("owner", owner));
        }
    }

    static List<MongoMigrationDefinition> ordered(List<MongoMigrationDefinition> definitions) {
        List<MongoMigrationDefinition> ordered = new ArrayList<>(definitions);
        ordered.sort(Comparator.comparingInt(MongoMigrationDefinition::version));
        Set<Integer> versions = new HashSet<>();
        for (MongoMigrationDefinition migration : ordered) {
            if (!versions.add(migration.version())) {
                throw new IllegalStateException("Two Mongo migrations use version " + migration.version()
                    + ". Give each @Migration a unique version and rebuild.");
            }
        }
        return List.copyOf(ordered);
    }

    private int apply(Mongo mongo, MongoDatabase database, List<MongoMigrationDefinition> migrations) {
        MongoCollection<Document> history = database.getCollection(HISTORY_COLLECTION);
        Map<Integer, Document> applied = new HashMap<>();
        for (Document entry : history.find()) {
            Object id = entry.get("_id");
            if (!(id instanceof Number number)) {
                throw new IllegalStateException("The " + HISTORY_COLLECTION + " collection has an entry without a numeric"
                    + " version. Restore the collection's migration records or rename the collection before starting.");
            }
            applied.put(number.intValue(), entry);
        }

        Set<Integer> available = new HashSet<>();
        migrations.forEach(migration -> available.add(migration.version()));
        for (int version : applied.keySet()) {
            if (!available.contains(version)) {
                throw new IllegalStateException("Mongo migration V" + version + " is recorded in " + HISTORY_COLLECTION
                    + " but is missing from this build. Restore that migration class; do not remove an applied migration.");
            }
        }

        int count = 0;
        for (MongoMigrationDefinition migration : migrations) {
            Document existing = applied.get(migration.version());
            if (existing != null) {
                if (!migration.checksum().equals(existing.getString("checksum"))) {
                    throw new IllegalStateException("Mongo migration V" + migration.version() + " has already run, but its"
                        + " checksum changed. Restore the applied migration and add a new version for the change.");
                }
                if (!migration.description().equals(existing.getString("description"))) {
                    throw new IllegalStateException("Mongo migration V" + migration.version() + " has already run, but its"
                        + " description changed. Restore the applied migration and add a new version for the change.");
                }
                continue;
            }

            long started = System.nanoTime();
            try {
                // With the app's keys bound, so a migration can encrypt existing values (MongoEncryption).
                mongo.withKeys(() -> {
                    try {
                        migration.migration().migrate(database);
                        return null;
                    } catch (Exception failure) {
                        throw new MigrationFailure(failure);
                    }
                });
                history.insertOne(new Document("_id", migration.version())
                    .append("description", migration.description())
                    .append("checksum", migration.checksum())
                    .append("appliedAt", Date.from(Instant.now())));
            } catch (Exception error) {
                throw new IllegalStateException("Mongo migration V" + migration.version() + " (" + migration.description()
                    + ") failed. Fix the database or migration, then retry; if the migration partly ran, make its operations"
                    + " safe to repeat before retrying.", error instanceof MigrationFailure wrapped ? wrapped.getCause() : error);
            }
            count++;
            LOG.log(System.Logger.Level.INFO, "Applied Mongo migration V" + migration.version() + " "
                + migration.description() + " in " + ((System.nanoTime() - started) / 1_000_000) + " ms");
        }
        if (count == 0) {
            LOG.log(System.Logger.Level.INFO, "MongoDB is up to date at migration V" + migrations.getLast().version());
        }
        return count;
    }

    private static void acquire(MongoCollection<Document> lock, String owner) {
        long deadline = System.nanoTime() + LOCK_WAIT.toNanos();
        while (true) {
            try {
                lock.insertOne(new Document("_id", "runner").append("owner", owner).append("createdAt", new Date()));
                return;
            } catch (MongoWriteException error) {
                if (error.getError().getCode() != 11000) {
                    throw error;
                }
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("Another Black Marlin process still holds the Mongo migration lock."
                        + " Wait for it to finish. If that process stopped, verify no migration is running and remove the"
                        + " stale runner document from " + LOCK_COLLECTION + ".");
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for the Mongo migration lock. Let migrations"
                        + " finish before starting another application instance.", interrupted);
                }
            }
        }
    }

    /** Carries a migration's checked exception out of {@link Mongo#withKeys}. */
    private static final class MigrationFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MigrationFailure(Exception cause) {
            super(cause);
        }
    }
}
