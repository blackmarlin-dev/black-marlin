package dev.blackmarlin.mongo;

import com.mongodb.client.model.Filters;
import java.util.Objects;

/**
 * A typed reference to an {@link Encrypt @Encrypt} component, generated in {@code <Document>_}.
 * An encrypted value can't be compared, sorted or matched by a pattern, so only null checks are
 * here; a searchable field's {@link SearchableProperty} adds {@code eq} and {@code in}.
 */
public class EncryptedProperty<E> {
    private final String name;

    public EncryptedProperty(String storedName) {
        this.name = Objects.requireNonNull(storedName);
    }

    public String name() { return name; }
    public MongoFilter<E> isNull() { return new MongoFilter<>(Filters.eq(name, null)); }
    public MongoFilter<E> isNotNull() { return new MongoFilter<>(Filters.ne(name, null)); }
    public MongoFilter<E> exists() { return new MongoFilter<>(Filters.exists(name, true)); }
    public MongoFilter<E> missing() { return new MongoFilter<>(Filters.exists(name, false)); }
}
