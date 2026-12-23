package dev.blackmarlin.mongo;

import java.util.Collection;
import java.util.Objects;

/**
 * A typed reference to an {@code @Encrypt(searchable = true)} component: {@code eq} and
 * {@code in} compare the value's keyed hash in {@code <field>_idx}, computed with the
 * {@link Mongo}'s keys when a repository runs the query.
 */
public final class SearchableProperty<E, T> extends EncryptedProperty<E> {
    private final String index;
    private final String where;

    public SearchableProperty(String storedName, String collection) {
        super(storedName);
        this.index = storedName + "_idx";
        this.where = collection + "." + storedName;
    }

    public MongoFilter<E> eq(T value) {
        Objects.requireNonNull(value, () -> "Can't compare " + name() + " with null. Use isNull() or isNotNull().");
        return new MongoFilter<>(MongoEncryption.matches(index, value, where));
    }

    public MongoFilter<E> in(Collection<? extends T> values) {
        return new MongoFilter<>(MongoEncryption.matchesAny(index, values, where));
    }
}
