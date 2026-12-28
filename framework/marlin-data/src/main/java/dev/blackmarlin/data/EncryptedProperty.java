package dev.blackmarlin.data;

/**
 * An {@link Encrypt @Encrypt} component in typed queries. Encrypted values can't be compared or
 * sorted, so it offers {@link #eq} (with {@code searchable = true}) and null checks only.
 *
 * @param <E> the entity
 * @param <T> the component's type
 */
public final class EncryptedProperty<E, T> {

    private final String name;
    private final String column;
    private final String index;
    private final String where;
    private final boolean json;

    /**
     * @param name   the component
     * @param column the encrypted column
     * @param index  the blind index column, or null when it isn't searchable
     * @param where  {@code table.column}, the encryption's associated data
     * @param json   whether the component is {@code @Json}
     */
    public EncryptedProperty(String name, String column, String index, String where, boolean json) {
        this.name = name;
        this.column = column;
        this.index = index;
        this.where = where;
        this.json = json;
    }

    public String name() {
        return name;
    }

    /**
     * Rows whose value equals {@code value}, through the blind index.
     *
     * @param value the value
     * @return the condition
     * @throws IllegalStateException when the component isn't searchable
     */
    public Condition<E> eq(T value) {
        if (index == null) {
            throw new IllegalStateException(name + " is @Encrypt without searchable = true, so it can't be searched. Add"
                + " searchable = true and an index column, or look rows up another way.");
        }
        if (value == null) {
            throw new IllegalArgumentException(name + ".eq(null) matches no rows; use isNull().");
        }
        return Condition.of(java.util.List.of(new Condition.Col(null, index, name), " = ?"),
            java.util.List.of(Sql.index(json ? Sql.json(value) : value, where)));
    }

    public Condition<E> isNull() {
        return Condition.of(java.util.List.of(new Condition.Col(null, column, name), " is null"), java.util.List.of());
    }

    public Condition<E> isNotNull() {
        return Condition.of(java.util.List.of(new Condition.Col(null, column, name), " is not null"), java.util.List.of());
    }
}
