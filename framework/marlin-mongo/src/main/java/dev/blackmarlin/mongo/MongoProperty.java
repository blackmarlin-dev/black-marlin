package dev.blackmarlin.mongo;

import com.mongodb.client.model.Filters;
import java.util.Collection;
import java.util.Objects;
import java.util.function.Function;

/** A typed reference to one stored component, generated in {@code <Document>_}. */
public final class MongoProperty<E, T> {
    private final String name;
    private final Function<T, Object> write;

    public MongoProperty(String storedName, Function<T, Object> write) {
        this.name = Objects.requireNonNull(storedName);
        this.write = Objects.requireNonNull(write);
    }

    public String name() { return name; }
    public MongoFilter<E> eq(T value) { return filter(Filters.eq(name, value(value))); }
    public MongoFilter<E> ne(T value) { return filter(Filters.ne(name, value(value))); }
    public MongoFilter<E> gt(T value) { return filter(Filters.gt(name, value(value))); }
    public MongoFilter<E> ge(T value) { return filter(Filters.gte(name, value(value))); }
    public MongoFilter<E> lt(T value) { return filter(Filters.lt(name, value(value))); }
    public MongoFilter<E> le(T value) { return filter(Filters.lte(name, value(value))); }
    public MongoFilter<E> in(Collection<? extends T> values) { return filter(Filters.in(name, values.stream().map(this::value).toList())); }
    public MongoFilter<E> notIn(Collection<? extends T> values) { return filter(Filters.nin(name, values.stream().map(this::value).toList())); }
    public MongoFilter<E> isNull() { return filter(Filters.eq(name, null)); }
    public MongoFilter<E> isNotNull() { return filter(Filters.ne(name, null)); }
    public MongoFilter<E> exists() { return filter(Filters.exists(name, true)); }
    public MongoFilter<E> missing() { return filter(Filters.exists(name, false)); }
    public MongoOrder<E> asc() { return new MongoOrder<>(name, true); }
    public MongoOrder<E> desc() { return new MongoOrder<>(name, false); }

    private Object value(T value) {
        Objects.requireNonNull(value, () -> "Can't compare " + name + " with null. Use isNull() or isNotNull().");
        return write.apply(value);
    }

    private MongoFilter<E> filter(org.bson.conversions.Bson value) { return new MongoFilter<>(value); }
}
