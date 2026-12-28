package dev.blackmarlin.data;

import java.util.List;

/**
 * One column of an entity's matching rows, for {@link Property#in(Subquery)}: from a repository's
 * {@code select(Customer_.id)}.
 *
 * <pre>{@code
 * orders.select()
 *     .where(Order_.customerId.in(customers.select(Customer_.id)
 *         .where(Customer_.country.eq("NG"))))
 *     .list();
 * }</pre>
 *
 * <p>The column's type is the outer property's, so {@code in} doesn't compile with a column of
 * another type. Its rows are filtered as a {@link Select}'s are: the current tenant, live rows,
 * and its joins.
 *
 * @param <E> the entity the subquery reads
 * @param <T> the column's type
 */
public final class Subquery<E, T> {

    private final Select<E> select;
    private final Property<E, T> column;

    Subquery(Select<E> select, Property<E, T> column) {
        this.select = select;
        this.column = column;
    }

    /** Joins the related table, as {@link Select#join} does. */
    public Subquery<E, T> join(Relation<E, ?> relation) {
        select.join(relation);
        return this;
    }

    /** Joins the related table, keeping rows without a related row, as {@link Select#leftJoin} does. */
    public Subquery<E, T> leftJoin(Relation<E, ?> relation) {
        select.leftJoin(relation);
        return this;
    }

    /** Filters the rows; several calls must all hold. */
    public Subquery<E, T> where(Condition<E> condition) {
        select.where(condition);
        return this;
    }

    /** Includes soft-deleted rows, as {@link Select#withDeleted} does. */
    public Subquery<E, T> withDeleted() {
        select.withDeleted();
        return this;
    }

    /** {@code select <column> from ...}, adding its values to {@code params}. */
    String sql(List<Object> params) {
        return "select " + select.render(column) + select.from(Select.relations(List.of(column)), params);
    }
}
