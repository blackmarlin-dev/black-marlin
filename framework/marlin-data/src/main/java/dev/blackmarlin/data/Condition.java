package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.List;

/**
 * A typed condition on entity {@code E}, built from its generated properties:
 * {@code Order_.status.eq(PAID).and(Order_.total.gt(min))}. The SQL uses {@code ?} for every value.
 *
 * <p>{@link #always()} is the condition that holds for every row, handy for filters built step by
 * step: {@code if (status != null) where = where.and(Order_.status.eq(status));}.
 *
 * @param sql    the SQL fragment, or {@code null} for {@link #always()}
 * @param params the values for its {@code ?}s, in order
 */
public record Condition<E>(String sql, List<Object> params) {

    private static final Condition<?> ALWAYS = new Condition<>(null, List.of());

    public Condition {
        params = params == null ? List.of() : java.util.Collections.unmodifiableList(new ArrayList<>(params));
    }

    /** The condition every row meets. */
    @SuppressWarnings("unchecked")
    public static <E> Condition<E> always() {
        return (Condition<E>) ALWAYS;
    }

    /** Whether this is {@link #always()}. */
    public boolean isAlways() {
        return sql == null;
    }

    /** Both conditions. */
    public Condition<E> and(Condition<E> other) {
        return join(other, "and");
    }

    /** Either condition. */
    public Condition<E> or(Condition<E> other) {
        if (isAlways() || other.isAlways()) {
            return always();
        }
        return join(other, "or");
    }

    /** The opposite of this condition. */
    public Condition<E> not() {
        if (isAlways()) {
            throw new IllegalStateException("not() of always() would match no rows; leave the condition out instead.");
        }
        return new Condition<>("not (" + sql + ")", params);
    }

    /** Every condition in {@code conditions}; {@link #always()} when there are none. */
    @SafeVarargs
    public static <E> Condition<E> allOf(Condition<E>... conditions) {
        Condition<E> out = always();
        for (Condition<E> c : conditions) {
            out = out.and(c);
        }
        return out;
    }

    private Condition<E> join(Condition<E> other, String operator) {
        if (other.isAlways()) {
            return this;
        }
        if (isAlways()) {
            return other;
        }
        List<Object> all = new ArrayList<>(params);
        all.addAll(other.params);
        return new Condition<>("(" + sql + ") " + operator + " (" + other.sql + ")", all);
    }

    @Override
    public String toString() {
        return isAlways() ? "always" : sql + " " + params;
    }
}
