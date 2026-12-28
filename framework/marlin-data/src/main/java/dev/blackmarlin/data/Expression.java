package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A value a query compares, orders by and selects: a column ({@link Property}) or an aggregate of
 * one ({@link Aggregate}), such as {@code Order_.total.sum()}. Generated properties and their
 * methods make these; applications don't subclass it.
 *
 * @param <E> the entity the query starts from
 * @param <T> the Java type of the value
 */
public abstract sealed class Expression<E, T> permits Property, Aggregate {

    Expression() {
    }

    /** The SQL as text and {@link Condition.Col}s, in order, as a {@link Condition} holds it. */
    abstract List<Object> parts();

    /** What is sent to the database for {@code value}, compared with this. */
    abstract Object bindValue(T value);

    /** Whether this is an aggregate, which only {@code having} and grouped selects take. */
    abstract boolean aggregate();

    public Condition<E> eq(T value) {
        return compare("=", bindValue(value));
    }

    public Condition<E> ne(T value) {
        return compare("<>", bindValue(value));
    }

    public Condition<E> gt(T value) {
        return compare(">", bindValue(value));
    }

    public Condition<E> ge(T value) {
        return compare(">=", bindValue(value));
    }

    public Condition<E> lt(T value) {
        return compare("<", bindValue(value));
    }

    public Condition<E> le(T value) {
        return compare("<=", bindValue(value));
    }

    public Ordering<E> asc() {
        return new Ordering<>(this, false);
    }

    public Ordering<E> desc() {
        return new Ordering<>(this, true);
    }

    /** {@code <this> <operator> ?}, with {@code value} already bound. */
    Condition<E> compare(String operator, Object value) {
        List<Object> out = new ArrayList<>(parts());
        out.add(" " + operator + " ?");
        Objects.requireNonNull(value, () -> "Can't compare " + this + " with null"
            + (aggregate() ? "." : ": use " + this + ".isNull() or isNotNull()."));
        return Condition.of(out, List.of(value), aggregate() ? toString() : null);
    }
}
