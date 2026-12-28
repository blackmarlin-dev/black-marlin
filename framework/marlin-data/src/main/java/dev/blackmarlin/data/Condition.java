package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * A typed condition on entity {@code E}, built from its generated properties:
 * {@code Order_.status.eq(PAID).and(Order_.total.gt(min))}. The SQL uses {@code ?} for every value.
 * A property of a joined relation, such as {@code Order_.customer.country}, gives a condition on
 * {@code E} too, so conditions on several tables combine with {@code and} and {@code or}.
 *
 * <p>{@link #always()} is the condition that holds for every row, handy for filters built step by
 * step: {@code if (status != null) where = where.and(Order_.status.eq(status));}.
 *
 * <p>The columns stay references until the query renders them: unqualified on one table, and
 * qualified by the table or the join's alias once a {@link Select} has joins.
 */
public final class Condition<E> {

    private static final Condition<?> ALWAYS = new Condition<>(List.of(), List.of(), true);

    /** A column a condition names: the root table's ({@code via} null) or a joined relation's. */
    record Col(Relation<?, ?> via, String column, String name) {

        /** {@code status}, or {@code Order_.customer.country} for a relation's column. */
        String describe() {
            return via == null ? name : via + "." + name;
        }
    }

    /** SQL text and {@link Col}s, in order. */
    private final List<Object> parts;
    private final List<Object> params;
    private final boolean always;

    /**
     * A condition written as SQL, with {@code ?} for each value, on the root table's columns:
     * {@code new Condition<>("total > ?", List.of(min))}.
     *
     * @param sql    the SQL fragment, or {@code null} for {@link #always()}
     * @param params the values for its {@code ?}s, in order
     */
    public Condition(String sql, List<Object> params) {
        this(sql == null ? List.of() : List.of(sql), params, sql == null);
    }

    private Condition(List<Object> parts, List<Object> params, boolean always) {
        this.parts = List.copyOf(parts);
        this.params = params == null ? List.of() : java.util.Collections.unmodifiableList(new ArrayList<>(params));
        this.always = always;
    }

    /** A condition from SQL text and column references, such as {@code [col, " = ?"]}. */
    static <E> Condition<E> of(List<Object> parts, List<Object> params) {
        return new Condition<>(parts, params, false);
    }

    /** The condition every row meets. */
    @SuppressWarnings("unchecked")
    public static <E> Condition<E> always() {
        return (Condition<E>) ALWAYS;
    }

    /** Whether this is {@link #always()}. */
    public boolean isAlways() {
        return always;
    }

    /** The SQL fragment with unqualified columns, or {@code null} for {@link #always()}. */
    public String sql() {
        return always ? null : render(c -> c.via() == null ? c.column() : c.via().alias() + "." + c.column());
    }

    /** The values for the {@code ?}s, in order. */
    public List<Object> params() {
        return params;
    }

    /** The SQL, with each column written by {@code column}. */
    String render(Function<Col, String> column) {
        StringBuilder out = new StringBuilder();
        for (Object part : parts) {
            out.append(part instanceof Col c ? column.apply(c) : (String) part);
        }
        return out.toString();
    }

    /** The relations whose columns this names, in order. */
    Set<Relation<?, ?>> relations() {
        Set<Relation<?, ?>> out = new LinkedHashSet<>();
        for (Object part : parts) {
            if (part instanceof Col c && c.via() != null) {
                out.add(c.via());
            }
        }
        return out;
    }

    /** The first column of {@code relation} this names, for messages. */
    Col first(Relation<?, ?> relation) {
        for (Object part : parts) {
            if (part instanceof Col c && c.via() == relation) {
                return c;
            }
        }
        return null;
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
        List<Object> out = new ArrayList<>(parts.size() + 2);
        out.add("not (");
        out.addAll(parts);
        out.add(")");
        return new Condition<>(out, params, false);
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
        List<Object> all = new ArrayList<>(parts.size() + other.parts.size() + 3);
        all.add("(");
        all.addAll(parts);
        all.add(") " + operator + " (");
        all.addAll(other.parts);
        all.add(")");
        List<Object> values = new ArrayList<>(params);
        values.addAll(other.params);
        return new Condition<>(all, values, false);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Condition<?> c && always == c.always && parts.equals(c.parts) && params.equals(c.params);
    }

    @Override
    public int hashCode() {
        return Objects.hash(parts, params, always);
    }

    @Override
    public String toString() {
        return isAlways() ? "always" : sql() + " " + params;
    }
}
