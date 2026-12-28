package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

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
 * qualified by the table or the join's alias once a {@link Select} has joins. A condition on an
 * aggregate, such as {@code Order_.total.sum().gt(min)}, goes in a grouped
 * {@link Projection}'s {@code having}. One with a subquery, from {@link Relation#exists} or
 * {@link Property#in(Subquery)}, renders only in a query, which adds the related table's filters.
 */
public final class Condition<E> {

    private static final Condition<?> ALWAYS = new Condition<>(List.of(), true, null);

    /** A column a condition names: the root table's ({@code via} null) or a joined relation's. */
    record Col(Relation<?, ?> via, String column, String name) {

        /** {@code status}, or {@code Order_.customer.country} for a relation's column. */
        String describe() {
            return via == null ? name : via + "." + name;
        }
    }

    /** A value, sent as the parameter where it stands. */
    private record Param(Object value) {
    }

    /** SQL written by hand, with its own parameters. */
    private record Raw(String sql, List<Object> params) {
    }

    /** {@code exists (select 1 from <relation's table> where <the link> and <inner>)}, or {@code not exists}. */
    record Exists(Relation<?, ?> relation, Condition<?> inner, boolean negated) {
    }

    /** A subquery, {@code select <column> from ...}, as {@code in (...)} holds it. */
    private record Sub(Subquery<?, ?> subquery) {
    }

    /** How a query writes what a condition refers to. */
    interface Renderer {
        String column(Col column);

        String exists(Exists exists, List<Object> params);
    }

    /** SQL text, {@link Col}s, values and subqueries, in order. */
    private final List<Object> parts;
    private final boolean always;
    /** The first aggregate this compares, such as {@code total.sum()}, or {@code null}. */
    private final String aggregate;

    /**
     * A condition written as SQL, with {@code ?} for each value, on the root table's columns:
     * {@code new Condition<>("total > ?", List.of(min))}.
     *
     * @param sql    the SQL fragment, or {@code null} for {@link #always()}
     * @param params the values for its {@code ?}s, in order
     */
    public Condition(String sql, List<Object> params) {
        this(sql == null ? List.of() : List.of(new Raw(sql, params == null ? List.of()
            : java.util.Collections.unmodifiableList(new ArrayList<>(params)))), sql == null, null);
    }

    private Condition(List<Object> parts, boolean always, String aggregate) {
        this.parts = java.util.Collections.unmodifiableList(new ArrayList<>(parts));
        this.always = always;
        this.aggregate = aggregate;
    }

    /** A condition from SQL text and column references, such as {@code [col, " = ?"]}, and a value per {@code ?}. */
    static <E> Condition<E> of(List<Object> parts, List<Object> params) {
        return of(parts, params, null);
    }

    /** As above; {@code aggregate} names the aggregate it compares, or is {@code null}. */
    static <E> Condition<E> of(List<Object> parts, List<Object> params, String aggregate) {
        List<Object> out = new ArrayList<>(parts.size() + params.size());
        Iterator<Object> values = params.iterator();
        for (Object part : parts) {
            if (!(part instanceof String text)) {
                out.add(part);
                continue;
            }
            int from = 0;
            for (int at = text.indexOf('?'); at >= 0; at = text.indexOf('?', from)) {
                if (at > from) {
                    out.add(text.substring(from, at));
                }
                out.add(new Param(values.next()));
                from = at + 1;
            }
            if (from < text.length()) {
                out.add(text.substring(from));
            }
        }
        if (values.hasNext()) {
            throw new IllegalArgumentException("More values than ? in " + parts + ".");
        }
        return new Condition<>(out, false, aggregate);
    }

    /** A value, as a part of {@link #ofParts}. */
    static Object param(Object value) {
        return new Param(value);
    }

    /** A condition from parts that already hold their values, as {@link QueryBuilder} reads them from its strings. */
    static <E> Condition<E> ofParts(List<Object> parts) {
        return new Condition<>(parts, false, null);
    }

    /** {@code exists} or {@code not exists} through {@code relation}, from {@link Relation#exists}. */
    static <E> Condition<E> exists(Relation<E, ?> relation, Condition<?> inner, boolean negated) {
        return new Condition<>(List.of(new Exists(relation, inner, negated)), false, null);
    }

    /** {@code <column> in (<subquery>)}, or {@code not in}, from {@link Property#in(Subquery)}. */
    static <E> Condition<E> in(Col column, Subquery<?, ?> subquery, boolean negated) {
        return new Condition<>(List.of(column, negated ? " not in (" : " in (", new Sub(subquery), ")"), false, null);
    }

    /** The first aggregate this compares, such as {@code total.sum()}, or {@code null}: only having takes those. */
    String aggregate() {
        return aggregate;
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

    /**
     * The SQL fragment with unqualified columns, or {@code null} for {@link #always()}. A condition
     * with a subquery fails: it renders only in a query.
     */
    public String sql() {
        return always ? null : render(new Renderer() {
            @Override
            public String column(Col c) {
                return c.via() == null ? c.column() : c.via().alias() + "." + c.column();
            }

            @Override
            public String exists(Exists exists, List<Object> params) {
                throw subqueryOutsideAQuery();
            }
        }, new ArrayList<>(), true);
    }

    /** The values for the {@code ?}s, in order. A condition with a subquery fails, as {@link #sql()} does. */
    public List<Object> params() {
        List<Object> out = new ArrayList<>();
        for (Object part : parts) {
            switch (part) {
                case Param p -> out.add(p.value());
                case Raw r -> out.addAll(r.params());
                case Exists e -> throw subqueryOutsideAQuery();
                case Sub s -> throw subqueryOutsideAQuery();
                default -> {
                }
            }
        }
        return java.util.Collections.unmodifiableList(out);
    }

    private static IllegalStateException subqueryOutsideAQuery() {
        return new IllegalStateException("This condition has a subquery (exists or in), whose SQL depends on the query that"
            + " runs it. Pass it to select().where(...) instead of reading its SQL.");
    }

    /** The SQL, with each column and {@code exists} written by {@code renderer}, adding the values to {@code params}. */
    String render(Renderer renderer, List<Object> params) {
        return render(renderer, params, false);
    }

    private String render(Renderer renderer, List<Object> params, boolean bare) {
        StringBuilder out = new StringBuilder();
        for (Object part : parts) {
            switch (part) {
                case String text -> out.append(text);
                case Col c -> out.append(renderer.column(c));
                case Param p -> {
                    out.append('?');
                    params.add(p.value());
                }
                case Raw r -> {
                    out.append(r.sql());
                    params.addAll(r.params());
                }
                case Exists e -> out.append(renderer.exists(e, params));
                case Sub s -> {
                    if (bare) {
                        throw subqueryOutsideAQuery();
                    }
                    out.append(s.subquery().sql(params));
                }
                default -> throw new IllegalStateException("Unknown part " + part);
            }
        }
        return out.toString();
    }

    /** The relations whose columns this names, in order; those in a subquery aren't this query's. */
    Set<Relation<?, ?>> relations() {
        Set<Relation<?, ?>> out = new LinkedHashSet<>();
        for (Object part : parts) {
            if (part instanceof Col c && c.via() != null) {
                out.add(c.via());
            }
        }
        return out;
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
        return new Condition<>(out, false, aggregate);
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
        return new Condition<>(all, false, aggregate != null ? aggregate : other.aggregate);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Condition<?> c && always == c.always && parts.equals(c.parts);
    }

    @Override
    public int hashCode() {
        return Objects.hash(parts, always);
    }

    @Override
    public String toString() {
        if (isAlways()) {
            return "always";
        }
        try {
            return sql() + " " + params();
        } catch (IllegalStateException subquery) {
            return "a condition with a subquery";
        }
    }
}
