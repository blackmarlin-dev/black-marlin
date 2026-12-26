package dev.blackmarlin.bench.data.mongo;

import org.bson.types.ObjectId;

/** The operations both Mongo stacks run, each the way that stack's documentation writes it. */
public interface MongoStore extends AutoCloseable {

    /** One document by id. */
    Object findById(ObjectId id);

    /** The 50 newest PAID orders. */
    Object newestPaid();

    /** One new document. */
    Object insertOne();

    /** {@code count} new documents in one call. */
    Object insertBatch(int count);

    /** Read a document, change its total, write it back with a version check. */
    Object updateTotal(ObjectId id);

    @Override
    void close();
}
