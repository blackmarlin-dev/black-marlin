package dev.blackmarlin.mongo;

import com.mongodb.client.MongoDatabase;

/** A one-time change to MongoDB collections, indexes, validators or stored documents. */
@FunctionalInterface
public interface MongoMigration {
    void migrate(MongoDatabase database) throws Exception;
}
