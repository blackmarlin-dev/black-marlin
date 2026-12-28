package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Changes columns of the rows that match, in one statement, from a repository's {@code update()}:
 *
 * <pre>{@code
 * long shipped = orders.update()
 *     .set(Order_.status, Status.SHIPPED)
 *     .set(Order_.shippedAt, Instant.now())
 *     .where(Order_.status.eq(Status.PAID).and(Order_.createdAt.lt(cutoff)))
 *     .execute();
 * }</pre>
 *
 * <p>As {@code update(entity)} does, it adds one to {@code @Version} and sets {@code @UpdatedAt}
 * and {@code @UpdatedBy}; it changes only the current tenant's live rows. It refuses to run
 * without a {@link #where}: {@link #all()} says you mean every row.
 *
 * @param <E> the entity
 */
public final class Update<E> {

    /**
     * The columns the repository keeps up to date. Generated repositories create one.
     *
     * @param version   the {@code @Version} column, or {@code null}
     * @param updatedAt the {@code @UpdatedAt} column, or {@code null}
     * @param updatedBy the {@code @UpdatedBy} column, or {@code null}
     * @param actor     who makes the change, for {@code updatedBy}; null when no one is signed in
     */
    public record Audit(String version, String updatedAt, String updatedBy, Supplier<Object> actor) {
    }

    private record Set(Property<?, ?> property, Object value) {
    }

    private final Select<E> select;
    private final Audit audit;
    private final List<Set> sets = new ArrayList<>();
    private boolean all;

    /** Called by generated repositories. */
    public Update(Select<E> select, Audit audit) {
        this.select = select;
        this.audit = audit;
    }

    /** Sets the column to {@code value}; {@link #setNull} clears it. */
    public <T> Update<E> set(Property<E, T> property, T value) {
        if (value == null) {
            throw new IllegalArgumentException("set(" + property + ", null): use setNull(" + property + ") to clear a column.");
        }
        return add(property, property.bind(value));
    }

    /** Clears the column. */
    public Update<E> setNull(Property<E, ?> property) {
        return add(property, null);
    }

    /** {@code set} for a value whose type is only known when it runs, from {@link WriteQueryBuilder#set}'s map. */
    @SuppressWarnings("unchecked")
    Update<E> setAny(Property<E, ?> property, Object value) {
        Object bound;
        try {
            bound = ((Property<E, Object>) property).bind(value);
        } catch (ClassCastException e) {
            throw new IllegalArgumentException("A " + value.getClass().getSimpleName() + " can't be stored in " + property
                + ". Pass a value of its component's type.");
        }
        return add(property, bound);
    }

    /** Includes soft-deleted rows, for {@code restore()}. */
    Update<E> withDeleted() {
        select.withDeleted();
        return this;
    }

    private Update<E> add(Property<E, ?> property, Object value) {
        if (property.via() != null) {
            throw new IllegalArgumentException("set(" + property + ", ...) changes another table. Update "
                + property.via().name() + " through its own repository.");
        }
        String column = property.column();
        TableModel<E> model = select.model();
        String managed = column.equals(model.id().column()) ? "the id"
            : column.equals(model.tenantColumn()) ? "the @TenantId"
            : column.equals(audit.version()) ? "the @Version"
            : column.equals(audit.updatedAt()) ? "the @UpdatedAt"
            : column.equals(audit.updatedBy()) ? "the @UpdatedBy" : null;
        if (managed != null) {
            throw new IllegalArgumentException(property + " is " + managed + " of " + model.entity() + ", which update()"
                + " doesn't set. Leave it out" + (managed.equals("the id") || managed.equals("the @TenantId") ? "."
                : ": update() keeps it current."));
        }
        for (Set s : sets) {
            if (s.property() == property) {
                throw new IllegalArgumentException(property + " is set twice on this update. Set it once.");
            }
        }
        sets.add(new Set(property, value));
        return this;
    }

    /** Joins the related table, so a condition can use its columns, as {@link Select#join} does. */
    public Update<E> join(Relation<E, ?> relation) {
        select.join(relation);
        return this;
    }

    /** Which rows to change; several calls must all hold. */
    public Update<E> where(Condition<E> condition) {
        select.where(condition);
        return this;
    }

    /** Changes every row (of the current tenant, and live), instead of those a {@link #where} picks. */
    public Update<E> all() {
        all = true;
        return this;
    }

    /** Runs the update and returns how many rows changed. */
    public long execute() {
        TableModel<E> model = select.model();
        if (sets.isEmpty()) {
            throw new IllegalStateException("update() sets nothing. Add set(...) or setNull(...).");
        }
        if (!select.filters() && !all) {
            throw new IllegalStateException("update() without where(...) would change every " + model.entity() + ". Add a"
                + " condition, or call all() to change every row.");
        }
        List<Object> params = new ArrayList<>();
        List<String> assignments = new ArrayList<>();
        for (Set s : sets) {
            if (s.value() == null) {
                assignments.add(s.property().column() + " = null");
            } else {
                assignments.add(s.property().column() + " = ?");
                params.add(s.value());
            }
        }
        if (audit.updatedBy() != null) {
            assignments.add(audit.updatedBy() + " = coalesce(?, " + audit.updatedBy() + ")");
            params.add(audit.actor() == null ? null : audit.actor().get());
        }
        if (audit.updatedAt() != null) {
            assignments.add(audit.updatedAt() + " = now()");
        }
        if (audit.version() != null) {
            assignments.add(audit.version() + " = " + audit.version() + " + 1");
        }
        String sql = "update " + model.table() + " set " + String.join(", ", assignments) + select.rows(params);
        return model.change(select.db(), sql, params, "update");
    }
}
