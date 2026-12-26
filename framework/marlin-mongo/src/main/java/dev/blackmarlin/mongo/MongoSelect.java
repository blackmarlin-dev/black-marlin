package dev.blackmarlin.mongo;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.bson.Document;
import org.bson.conversions.Bson;

/** A reusable, single-use query builder for a generated document repository. */
public final class MongoSelect<T, ID> {
    private final DocumentRepository<T, ID> repository;
    private Bson filter = new Document();
    private final List<MongoOrder<T>> order = new ArrayList<>();
    private int skip;
    private Integer limit;
    private boolean withDeleted;

    MongoSelect(DocumentRepository<T, ID> repository) { this.repository = repository; }

    public MongoSelect<T, ID> where(MongoFilter<T> condition) {
        filter = com.mongodb.client.model.Filters.and(filter, condition.bson());
        return this;
    }

    @SafeVarargs
    public final MongoSelect<T, ID> orderBy(MongoOrder<T>... keys) {
        for (MongoOrder<T> key : keys) order.add(key);
        return this;
    }

    public MongoSelect<T, ID> limit(int rows) {
        if (rows < 0) throw new IllegalArgumentException("limit can't be negative: " + rows + ".");
        limit = rows;
        return this;
    }

    public MongoSelect<T, ID> skip(int rows) {
        if (rows < 0) throw new IllegalArgumentException("skip can't be negative: " + rows + ".");
        skip = rows;
        return this;
    }

    public MongoSelect<T, ID> withDeleted() {
        if (!repository.supportsSoftDelete()) throw new IllegalStateException("This document has no @DeletedAt component; remove withDeleted().");
        withDeleted = true;
        return this;
    }

    public List<T> list() {
        return limit != null && limit == 0 ? List.of() : repository.selectList(filter, sort(), skip, limit, withDeleted);
    }
    public Optional<T> first() {
        if (limit != null && limit == 0) return Optional.empty();
        int rows = limit == null ? 1 : Math.min(limit, 1);
        return repository.selectList(filter, sort(), skip, rows, withDeleted).stream().findFirst();
    }
    public long count() { return repository.selectCount(filter, withDeleted); }
    public boolean exists() { return repository.selectExists(filter, withDeleted); }

    public Page<T> page(PageRequest request) {
        List<MongoOrder<T>> requested = new ArrayList<>(order);
        for (Sort.Order key : request.sort().orders()) requested.add(new MongoOrder<>(repository.storedField(key.property()), key.ascending()));
        Bson by = toSort(requested);
        return repository.selectPage(filter, by, request, withDeleted);
    }

    private Bson sort() { return toSort(order); }

    /**
     * Exactly the keys asked for: an index serves only the sort it was built for, so adding
     * {@code _id} here made MongoDB read and sort every match to return a few. Pages add it
     * themselves, for a stable order across pages.
     */
    private Bson toSort(List<MongoOrder<T>> keys) {
        Document result = new Document();
        keys.forEach(key -> result.put(key.field(), key.ascending() ? 1 : -1));
        return result.isEmpty() ? null : result;
    }
}
