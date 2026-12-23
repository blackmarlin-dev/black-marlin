package dev.blackmarlin.locks;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import dev.blackmarlin.mongo.Mongo;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.bson.conversions.Bson;

/**
 * Locks in the MongoDB collection {@code marlin_locks}, one document per name. Leases are timed by
 * the server's clock ({@code $$NOW}), so instances needn't agree on the time.
 */
public final class MongoLocks implements LockStore {

    /** The collection. */
    public static final String COLLECTION = "marlin_locks";

    private final Mongo mongo;

    public MongoLocks(Mongo mongo) {
        this.mongo = mongo;
    }

    private MongoCollection<Document> locks() {
        return mongo.database().getCollection(COLLECTION);
    }

    @Override
    public long tryAcquire(String name, String owner, Duration lease) {
        // The check runs in the update, on the server's clock: MongoDB doesn't allow $expr in an
        // upsert's filter. Free means no owner, or a lease that has lapsed.
        Document free = new Document("$or", List.of(
            new Document("$eq", java.util.Arrays.asList(new Document("$ifNull", java.util.Arrays.asList("$owner", null)), null)),
            new Document("$lt", List.of("$leaseUntil", "$$NOW"))));
        List<Bson> take = List.of(
            new Document("$set", new Document("free", free)),
            new Document("$set", new Document("owner", cond(new Document("$literal", owner), "$owner"))
                .append("leaseUntil", cond(new Document("$add", List.of("$$NOW", lease.toMillis())), "$leaseUntil"))
                .append("token", cond(new Document("$add", List.of(new Document("$ifNull", List.of("$token", 0L)), 1L)), "$token"))),
            new Document("$unset", "free"));
        try {
            Document after = locks().findOneAndUpdate(Filters.eq("_id", name), take,
                new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
            return after != null && owner.equals(after.getString("owner")) ? after.get("token", Number.class).longValue() : -1;
        } catch (MongoWriteException | MongoCommandException e) {
            if (code(e) == 11000) {
                return -1; // Another instance created the lock's document at the same moment, and holds it.
            }
            throw e;
        }
    }

    private static Document cond(Object taken, String kept) {
        return new Document("$cond", List.of("$free", taken, kept));
    }

    @Override
    public boolean renew(String name, String owner, long token, Duration lease) {
        return locks().updateOne(held(name, owner, token), List.of(new Document("$set",
            new Document("leaseUntil", new Document("$add", List.of("$$NOW", lease.toMillis())))))).getMatchedCount() == 1;
    }

    @Override
    public void release(String name, String owner, long token) {
        locks().updateOne(held(name, owner, token), Updates.combine(Updates.set("owner", null),
            Updates.set("leaseUntil", new Date(0))));
    }

    @Override
    public Optional<LockHolder> holder(String name) {
        // The lease left on the server's clock, as leases are taken and renewed.
        Document lock = locks().aggregate(List.of(
            new Document("$match", new Document("_id", name)),
            new Document("$project", new Document("owner", 1).append("token", 1)
                .append("left", new Document("$subtract", List.of("$leaseUntil", "$$NOW")))))).first();
        if (lock == null || lock.getString("owner") == null) {
            return Optional.empty();
        }
        long left = lock.get("left", Number.class).longValue();
        return left <= 0 ? Optional.empty()
            : Optional.of(new LockHolder(lock.getString("owner"), lock.get("token", Number.class).longValue(), left));
    }

    private static Bson held(String name, String owner, long token) {
        return Filters.and(Filters.eq("_id", name), Filters.eq("owner", owner), Filters.eq("token", token));
    }

    private static int code(RuntimeException e) {
        return e instanceof MongoWriteException write ? write.getError().getCode() : ((MongoCommandException) e).getErrorCode();
    }
}
