package dev.blackmarlin.mongo;

import com.mongodb.client.model.Filters;
import java.util.Collection;
import java.util.List;
import org.bson.conversions.Bson;

/** A typed predicate generated from a document's record components. */
public final class MongoFilter<T> {
    private final Bson bson;

    MongoFilter(Bson bson) { this.bson = java.util.Objects.requireNonNull(bson); }

    Bson bson() { return bson; }

    public MongoFilter<T> and(MongoFilter<T> other) { return new MongoFilter<>(Filters.and(bson, other.bson)); }
    public MongoFilter<T> or(MongoFilter<T> other) { return new MongoFilter<>(Filters.or(bson, other.bson)); }
    public MongoFilter<T> not() { return new MongoFilter<>(Filters.nor(bson)); }

    @SafeVarargs
    public static <T> MongoFilter<T> and(MongoFilter<T>... filters) {
        if (filters.length == 0) return all();
        List<Bson> parts = new java.util.ArrayList<>(filters.length);
        for (MongoFilter<T> filter : filters) parts.add(filter.bson);
        return new MongoFilter<>(Filters.and(parts));
    }

    @SafeVarargs
    public static <T> MongoFilter<T> or(MongoFilter<T>... filters) {
        if (filters.length == 0) throw new IllegalArgumentException("or(...) needs at least one filter.");
        List<Bson> parts = new java.util.ArrayList<>(filters.length);
        for (MongoFilter<T> filter : filters) parts.add(filter.bson);
        return new MongoFilter<>(Filters.or(parts));
    }

    public static <T> MongoFilter<T> all() { return new MongoFilter<>(new org.bson.Document()); }
}
