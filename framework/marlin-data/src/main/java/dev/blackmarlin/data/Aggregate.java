package dev.blackmarlin.data;

import java.util.List;
import java.util.function.Function;

/**
 * An aggregate of a column, from its property: {@code Order_.id.count()},
 * {@code Order_.total.sum()}. A grouped {@link Projection} selects and orders by it, and
 * {@code having} compares it:
 *
 * <pre>{@code
 * orders.select(CustomerSpend.class)
 *     .columns(Order_.customerId, Order_.id.count(), Order_.total.sum())
 *     .groupBy(Order_.customerId)
 *     .having(Order_.total.sum().gt(new BigDecimal("100000")))
 *     .list();
 * }</pre>
 *
 * <p>Its type is the one Postgres returns: {@code count} is {@code Long}, {@code sum} of an
 * {@code int} is {@code Long}, {@code avg} is {@code BigDecimal}. Over no rows, every aggregate
 * but {@code count} is null.
 */
public final class Aggregate<E, T> extends Expression<E, T> {

    private final String function;
    private final boolean distinct;
    private final Property<E, ?> of;
    private final Property.Reader<T> reader;
    private final Function<T, Object> binder;

    Aggregate(String function, boolean distinct, Property<E, ?> of, Property.Reader<T> reader, Function<T, Object> binder) {
        this.function = function;
        this.distinct = distinct;
        this.of = of;
        this.reader = reader;
        this.binder = binder;
    }

    @Override
    List<Object> parts() {
        return List.of(function + (distinct ? "(distinct " : "("), of.col(), ")");
    }

    @Override
    Object bindValue(T value) {
        return value == null ? null : binder.apply(value);
    }

    @Override
    boolean aggregate() {
        return true;
    }

    /** Reads this aggregate's value from the column {@code label} of a row. */
    T read(java.sql.ResultSet row, String label) throws java.sql.SQLException {
        if (reader == null) {
            throw new IllegalStateException(this + " can't be read back: " + of + " has no reader. Select it into a record"
                + " with select(Record.class).columns(...) instead.");
        }
        return reader.read(row, label);
    }

    /** {@code total.sum()}, or {@code Order_.customer.id.countDistinct()}. */
    @Override
    public String toString() {
        return of + "." + (function.equals("count") && distinct ? "countDistinct" : function) + "()";
    }
}
