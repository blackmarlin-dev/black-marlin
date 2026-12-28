package dev.blackmarlin.data;

import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A typed query on one entity's table, from a repository's {@code select()}:
 *
 * <pre>{@code
 * List<Order> paid = orders.select()
 *     .where(Order_.status.eq(PAID).and(Order_.total.ge(min)))
 *     .orderBy(Order_.createdAt.desc())
 *     .limit(20)
 *     .list();
 *
 * Slice<Order> slice = orders.select().orderBy(Order_.createdAt.desc()).slice(20, cursor);
 *
 * List<Order> nigerian = orders.select()
 *     .join(Order_.customer)
 *     .where(Order_.customer.country.eq("NG"))
 *     .list();
 * }</pre>
 *
 * <p>{@link #join} and {@link #leftJoin} follow a generated {@link Relation}; its properties then
 * work in {@code where} and {@code orderBy}. Each root row comes back once, whatever the joins.
 * {@link #aggregate} reads one total over the matching rows; a repository's
 * {@code select(Record.class)} reads columns and grouped totals into records ({@link Projection}).
 *
 * <p>Results are always ordered, with the id last, so pages never overlap. A tenant-scoped entity
 * is filtered by the current tenant, and one with {@link DeletedAt} skips deleted rows unless
 * {@link #withDeleted} is called, as in every generated query. A {@code Select} is a builder:
 * build it, run it once, and don't share it between threads.
 */
public final class Select<E> {

    /**
     * Loads result shapes for rows, as the repository's {@code details(rows)} methods do. Generated
     * repositories pass one.
     */
    @FunctionalInterface
    public interface Shapes<E> {
        /** The rows as {@code shape}s, in their order; fails when the repository has no such shape. */
        List<?> load(Class<?> shape, List<E> rows);
    }

    private record Join<E>(Relation<E, ?> relation, boolean left) {
    }

    private final Db db;
    private final TableModel<E> model;
    private final Supplier<Object> tenant;
    private final Supplier<String> scope;
    private final Shapes<E> shapes;
    private final List<Join<E>> joins = new ArrayList<>();
    private Condition<E> where = Condition.always();
    private final List<Ordering<E>> orders = new ArrayList<>();
    private Integer limit;
    private long offset;
    private boolean withDeleted;
    /** {@code for update} and the rest, with the method that set it for messages; null when unlocked. */
    private String lock;
    private String lockMethod;
    private String lockWait = "";
    /** Writes this select's columns and {@code exists} subqueries into a condition's SQL. */
    private final Condition.Renderer renderer = new Condition.Renderer() {
        @Override
        public String column(Condition.Col c) {
            return Select.this.column(c);
        }

        @Override
        public String exists(Condition.Exists exists, List<Object> params) {
            return Select.this.exists(exists, params);
        }
    };

    /**
     * Called by generated repositories.
     *
     * @param tenant the current tenant's id as the column holds it, or {@code null} for none; the
     *               supplier itself is {@code null} when the entity has no {@code @TenantId}
     */
    public Select(Db db, TableModel<E> model, Supplier<Object> tenant) {
        this(db, model, tenant, null, null);
    }

    /**
     * Called by generated repositories.
     *
     * @param tenant the current tenant's id as the column holds it, as above
     * @param scope  the current tenant as {@code Tenants.scope()} gives it, for joined tables that
     *               are tenant-scoped; {@code null} when the repository has no {@code Tenants}
     * @param shapes the repository's result shapes, for {@link #into}, or {@code null}
     */
    public Select(Db db, TableModel<E> model, Supplier<Object> tenant, Supplier<String> scope, Shapes<E> shapes) {
        this.db = db;
        this.model = model;
        this.tenant = tenant;
        this.scope = scope;
        this.shapes = shapes;
    }

    /**
     * Joins the related table, so the relation's properties can be used in {@link #where} and
     * {@link #orderBy}. Rows without a related row are left out; {@link #leftJoin} keeps them.
     */
    public Select<E> join(Relation<E, ?> relation) {
        return addJoin(relation, false);
    }

    /** Joins the related table, keeping rows that have no related row: its properties read as null. */
    public Select<E> leftJoin(Relation<E, ?> relation) {
        return addJoin(relation, true);
    }

    private Select<E> addJoin(Relation<E, ?> relation, boolean left) {
        for (Join<E> j : joins) {
            if (j.relation() == relation) {
                throw new IllegalStateException(relation + " is joined twice on this select. Join it once.");
            }
        }
        if (relation.tenantColumn() != null && scope == null) {
            throw new IllegalStateException(relation + " is tenant-scoped, but this select has no current tenant to filter it"
                + " by. Use the repository's select(), which has one.");
        }
        joins.add(new Join<>(relation, left));
        return this;
    }

    /**
     * Loads each row as a result shape of the repository, such as {@code OrderDetails}: the same
     * queries as {@code orders.details(rows)}, one per relation, never one per row.
     */
    public <S> Into<S> into(Class<S> shape) {
        if (shapes == null) {
            throw new IllegalStateException(model.entity() + "'s repository has no result shapes. Declare a record in it whose"
                + " first component is the " + model.entity() + ", such as record " + model.entity() + "Details("
                + model.entity() + " " + Character.toLowerCase(model.entity().charAt(0)) + model.entity().substring(1)
                + ", ...).");
        }
        return new Into<>(shape);
    }

    /** This select's rows as result shapes, from {@link #into}. */
    public final class Into<S> {

        private final Class<S> shape;

        private Into(Class<S> shape) {
            this.shape = shape;
        }

        public List<S> list() {
            return load(Select.this.list());
        }

        /** The first row in order. */
        public Optional<S> first() {
            return load(Select.this.first().stream().toList()).stream().findFirst();
        }

        /** One page by number, with the total. */
        public Page<S> page(PageRequest request) {
            Page<E> rows = Select.this.page(request);
            return new Page<>(load(rows.items()), rows.page(), rows.size(), rows.total());
        }

        @SuppressWarnings("unchecked")
        private List<S> load(List<E> rows) {
            return (List<S>) shapes.load(shape, rows);
        }
    }
    /** Adds a condition; several calls must all hold. */
    public Select<E> where(Condition<E> condition) {
        if (condition.aggregate() != null) {
            throw new IllegalStateException("where(...) can't compare " + condition.aggregate() + ": where filters rows"
                + " before they're grouped. Compare it in having(...), on a select(Record.class) with groupBy(...).");
        }
        where = where.and(condition);
        return this;
    }

    /**
     * Includes soft-deleted rows, for a trash view or an audit. Add
     * {@code where(Order_.deletedAt.isNotNull())} for only those. {@link #delete} still only
     * marks live rows.
     */
    public Select<E> withDeleted() {
        if (model.deletedColumn() == null) {
            throw new IllegalStateException(model.entity() + " has no @DeletedAt component, so there are no deleted rows to"
                + " include. Remove withDeleted().");
        }
        withDeleted = true;
        return this;
    }

    /** Orders by these properties, after any from earlier calls. */
    @SafeVarargs
    public final Select<E> orderBy(Ordering<E>... orderings) {
        for (Ordering<E> ordering : orderings) {
            ordering.property();
            orders.add(ordering);
        }
        return this;
    }

    /** Orders by property names, such as a {@code ?sort=} parameter; an unknown name is a 400. */
    public Select<E> orderBy(Sort sort) {
        for (Sort.Order order : sort.orders()) {
            orders.add(new Ordering<>(model.property(order.property()), !order.ascending()));
        }
        return this;
    }

    /** At most {@code rows} rows. */
    public Select<E> limit(int rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("limit can't be negative: " + rows + ".");
        }
        this.limit = rows;
        return this;
    }

    /** Skips {@code rows} rows. For deep pages prefer {@link #slice}, which doesn't read the skipped rows. */
    public Select<E> offset(long rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("offset can't be negative: " + rows + ".");
        }
        this.offset = rows;
        return this;
    }

    /**
     * Locks the rows it returns until the transaction ends, so no other transaction changes or
     * locks them meanwhile: {@code select ... for update}. Run it in a transaction
     * ({@code @Transactional} or {@code db.inTransaction(...)}); outside one, the lock would end
     * with the statement, so it throws. Add {@link #skipLocked} to skip rows others hold, as a
     * job queue does, or {@link #noWait} to fail instead of waiting.
     */
    public Select<E> forUpdate() {
        return lock("for update", "forUpdate()");
    }

    /** As {@link #forUpdate}, but lets others insert rows that reference these: for changes that keep the key. */
    public Select<E> forNoKeyUpdate() {
        return lock("for no key update", "forNoKeyUpdate()");
    }

    /** A shared lock: others can read and share-lock the rows, but not change them until the transaction ends. */
    public Select<E> forShare() {
        return lock("for share", "forShare()");
    }

    /** Leaves out rows another transaction has locked, instead of waiting for them. */
    public Select<E> skipLocked() {
        return lockWait(" skip locked", "skipLocked()");
    }

    /** Fails at once when another transaction holds one of the rows, instead of waiting. */
    public Select<E> noWait() {
        return lockWait(" nowait", "noWait()");
    }

    /** Takes a lock; {@code method} names the call that asked for it, for messages. */
    Select<E> lock(String clause, String method) {
        if (lock != null) {
            throw new IllegalStateException(method + " after " + lockMethod + ": a select takes one lock. Keep one.");
        }
        lock = clause;
        lockMethod = method;
        return this;
    }

    Select<E> lockWait(String clause, String method) {
        if (lock == null) {
            throw new IllegalStateException(method + " goes after forUpdate(), forNoKeyUpdate() or forShare().");
        }
        lockWait = clause;
        return this;
    }

    /** {@code for update [of table] [skip locked]}, or nothing; fails outside a transaction. */
    String lockSql() {
        return lockSql(true);
    }

    /** As above; without {@code check}, as {@code getSql()} shows it, also outside a transaction. */
    String lockSql(boolean check) {
        if (lock == null) {
            return "";
        }
        if (check && !db.inTransaction()) {
            throw new IllegalStateException(lockMethod + " locks rows until the transaction ends, but this select runs"
                + " outside one, so the lock would end with the statement. Run it in a @Transactional method or in"
                + " db.inTransaction(...).");
        }
        String table = model.table().substring(model.table().lastIndexOf('.') + 1);
        return " " + lock + (joins.isEmpty() ? "" : " of " + table) + lockWait;
    }

    /** Refuses a lock for a statement that returns no rows to lock. */
    private void unlocked(String method) {
        if (lock != null) {
            throw new IllegalStateException(method + " can't lock rows: Postgres locks the rows a select returns. Remove "
                + lockMethod + ", or lock the rows with list() first.");
        }
    }

    public List<E> list() {
        List<Object> params = new ArrayList<>();
        return db.query(listSql(params, true), model.mapper(), params.toArray());
    }

    /** The SQL {@link #list} runs, adding its values to {@code params}; {@code check} as {@link #lockSql(boolean)}. */
    String listSql(List<Object> params, boolean check) {
        String sql = "select " + columns() + " from " + model.table() + filtered(where, params) + orderSql(keys());
        if (limit != null) {
            sql += " limit ?";
            params.add(limit);
        }
        if (offset > 0) {
            sql += " offset ?";
            params.add(offset);
        }
        return sql + lockSql(check);
    }

    /** The first row in order. */
    public Optional<E> first() {
        limit = 1;
        return list().stream().findFirst();
    }

    public long count() {
        unlocked("count()");
        return countRows();
    }

    /** The matching rows' count, whatever the lock, limit and offset: the total beside a locked page. */
    long total() {
        return countRows();
    }

    private long countRows() {
        List<Object> params = new ArrayList<>();
        String sql = joins.isEmpty()
            ? "select count(*) from " + model.table() + whereSql(where, params)
            : "select count(*) from " + model.table() + " where " + root(model.id().column()) + " in (" + matching(where, params)
                + ")";
        return db.queryOne(sql, row -> row.getLong(1), params.toArray()).orElseThrow();
    }

    public boolean exists() {
        unlocked("exists()");
        List<Object> params = new ArrayList<>();
        String sql = "select exists(select 1 from " + model.table() + joinSql(joins, params) + whereSql(where, params) + ")";
        return db.queryOne(sql, row -> row.getBoolean(1), params.toArray()).orElseThrow();
    }

    /** One page by number, with the total; the request's sort follows any {@link #orderBy}. */
    public Page<E> page(PageRequest request) {
        orderBy(request.sort());
        limit = request.size();
        offset = request.offset();
        List<E> items = list();
        return new Page<>(items, request.page(), request.size(), countRows());
    }

    /**
     * One page by cursor (keyset pagination): rows after the cursor's row in this order, read
     * with an index seek instead of skipping rows, so page 1000 costs what page 1 does, and rows
     * added meanwhile don't shift pages. Pass {@code null} for the first page, then the
     * {@link Slice#next()} you got. Order by columns that are never null.
     *
     * @param size   rows per slice, 1 to {@link PageRequest#MAX_SIZE}
     * @param cursor the previous slice's {@code next}, or {@code null}
     */
    public Slice<E> slice(int size, String cursor) {
        if (size < 1 || size > PageRequest.MAX_SIZE) {
            throw HttpStatusException.badRequest("A slice holds 1 to " + PageRequest.MAX_SIZE + " rows, not " + size + ".");
        }
        if (limit != null || offset > 0) {
            throw new IllegalStateException("slice() pages by cursor, so remove limit() and offset().");
        }
        List<Ordering<E>> keys = keys();
        for (Ordering<E> key : keys) {
            if (key.property().via() != null) {
                throw new IllegalStateException("slice() pages by " + model.entity() + "'s own columns, but this select orders"
                    + " by " + key.property() + ". Order by " + model.entity() + "'s columns, or use page().");
            }
        }
        Condition<E> condition = cursor == null ? where : where.and(after(keys, decode(keys, cursor)));
        List<Object> params = new ArrayList<>();
        String sql = "select " + columns() + " from " + model.table() + filtered(condition, params) + orderSql(keys)
            + " limit ?";
        params.add(size + 1);
        List<E> rows = db.query(sql + lockSql(), model.mapper(), params.toArray());
        if (rows.size() <= size) {
            return new Slice<>(rows, null);
        }
        return new Slice<>(rows.subList(0, size), encode(keys, rows.get(size - 1)));
    }

    /**
     * One aggregate over the matching rows, such as the sum of their totals:
     * {@code orders.select().where(Order_.status.eq(PAID)).aggregate(Order_.total.sum())}. Empty
     * when the aggregate is null, as every aggregate but {@code count} is over no rows.
     */
    public <T> Optional<T> aggregate(Aggregate<E, T> aggregate) {
        unlocked("aggregate(" + aggregate + ")");
        if (!orders.isEmpty() || limit != null || offset > 0) {
            throw new IllegalStateException("aggregate(" + aggregate + ") reads one value over every matching row, so"
                + " remove orderBy(...), limit() and offset().");
        }
        List<Object> params = new ArrayList<>();
        String sql = "select " + render(aggregate) + " as value" + from(relations(List.of(aggregate)), params);
        List<T> rows = db.query(sql, row -> aggregate.read(row, "value"), params.toArray());
        return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.getFirst());
    }

    /**
     * Deletes the matching rows and returns how many. Needs a {@link #where}: to empty a table,
     * write the SQL yourself. With {@link DeletedAt}, marks live rows deleted instead.
     */
    public long delete() {
        unlocked("delete()");
        if (where.isAlways()) {
            throw new IllegalStateException("delete() without where(...) would delete every " + model.entity()
                + ". Add a condition; to empty the table, write the SQL with Db.");
        }
        List<Object> params = new ArrayList<>();
        if (model.deletedColumn() != null) {
            withDeleted = false;
            String rows = rows(params);
            return model.change(db, "update " + model.table() + " set " + model.deletedColumn() + " = now()" + rows, params,
                "delete");
        }
        String rows = rows(params);
        return model.change(db, "delete from " + model.table() + rows, params, "delete");
    }

    /**
     * Removes the matching rows of an entity with {@link DeletedAt}, instead of marking them
     * deleted; with {@link #withDeleted}, rows already marked too, such as to empty the trash.
     * Needs a {@link #where}, as {@link #delete} does.
     */
    public long hardDelete() {
        unlocked("hardDelete()");
        if (model.deletedColumn() == null) {
            throw new IllegalStateException(model.entity() + " has no @DeletedAt component, so delete() already removes"
                + " rows. Use delete().");
        }
        if (where.isAlways()) {
            throw new IllegalStateException("hardDelete() without where(...) would delete every " + model.entity()
                + ". Add a condition; to empty the table, write the SQL with Db.");
        }
        List<Object> params = new ArrayList<>();
        String rows = rows(params);
        return model.change(db, "delete from " + model.table() + rows, params, "delete");
    }

    /** The where clause of an update or delete: straight, or through {@code id in (...)} with joins. */
    String rows(List<Object> params) {
        return joins.isEmpty() ? whereSql(where, params)
            : " where " + root(model.id().column()) + " in (" + matching(where, params) + ")";
    }

    /** Whether a {@link #where} narrows the rows. */
    boolean filters() {
        return !where.isAlways();
    }

    // ------------------------------------------------------------------ for Projection

    Db db() {
        return db;
    }

    TableModel<E> model() {
        return model;
    }

    /** An expression's SQL, with its columns qualified once there are joins. */
    String render(Expression<E, ?> expression) {
        StringBuilder out = new StringBuilder();
        for (Object part : expression.parts()) {
            out.append(part instanceof Condition.Col c ? column(c) : (String) part);
        }
        return out.toString();
    }

    /** A condition's SQL, with its columns qualified once there are joins; its params are the caller's to add. */
    String condition(Condition<E> condition, List<Object> params) {
        return condition.render(renderer, params);
    }

    /** The relations whose columns {@code expressions} read. */
    static <E> Set<Relation<?, ?>> relations(List<? extends Expression<E, ?>> expressions) {
        Set<Relation<?, ?>> out = new LinkedHashSet<>();
        for (Expression<E, ?> e : expressions) {
            for (Object part : e.parts()) {
                if (part instanceof Condition.Col c && c.via() != null) {
                    out.add(c.via());
                }
            }
        }
        return out;
    }

    /**
     * {@code from}, the joins and {@code where}, for a select that reads the columns of
     * {@code read}: a to-many join it reads is joined straight, so each related row is a row, as
     * SQL does; one it only filters by goes through {@code id in (...)}, so root rows don't repeat.
     */
    String from(Set<Relation<?, ?>> read, List<Object> params) {
        List<Join<E>> many = joins.stream().filter(j -> !j.relation().single()).toList();
        Join<E> straight = many.stream().filter(j -> read.contains(j.relation())).findFirst().orElse(null);
        if (straight == null) {
            return " from " + model.table() + filtered(where, params);
        }
        for (Join<E> other : many) {
            if (other != straight) {
                throw new IllegalStateException("This select reads " + straight.relation() + " and also joins "
                    + other.relation() + ": each " + straight.relation() + " row would repeat once per "
                    + other.relation() + " row, and totals would count it again. Run them as two selects.");
            }
        }
        return " from " + model.table() + joinSql(joins, params) + whereSql(where, params);
    }

    // ------------------------------------------------------------------ SQL

    private Object currentTenant() {
        return tenant == null ? null : tenant.get();
    }

    /** The selected columns: as the model lists them, qualified by the table once there are joins. */
    private String columns() {
        if (joins.isEmpty()) {
            return model.columns();
        }
        StringBuilder out = new StringBuilder();
        for (String column : model.columns().split(", ")) {
            out.append(out.isEmpty() ? "" : ", ").append(root(column));
        }
        return out.toString();
    }

    /** A column of the root table: qualified by the table once there are joins. */
    String root(String column) {
        return joins.isEmpty() ? column : model.table() + "." + column;
    }

    /** A column a condition or ordering names; a relation's needs its join. */
    private String column(Condition.Col c) {
        if (c.via() == null) {
            return root(c.column());
        }
        joined(c.via(), c);
        return c.via().alias() + "." + c.column();
    }

    private Join<E> joined(Relation<?, ?> relation, Condition.Col c) {
        for (Join<E> j : joins) {
            if (j.relation() == relation) {
                return j;
            }
        }
        throw new IllegalStateException(c.describe() + " needs .join(" + relation + ") or .leftJoin(" + relation
            + ") on this select.");
    }

    /**
     * The joins and the where clause for a list: straight through when no join can repeat a
     * root row; otherwise the to-one joins (for ordering) and {@code id in (...)} through every join.
     */
    private String filtered(Condition<E> condition, List<Object> params) {
        if (joins.stream().allMatch(j -> j.relation().single())) {
            return joinSql(joins, params) + whereSql(condition, params);
        }
        List<Join<E>> single = joins.stream().filter(j -> j.relation().single()).toList();
        String outer = joinSql(single, params);
        return outer + " where " + root(model.id().column()) + " in (" + matching(condition, params) + ")";
    }

    /** {@code select <id> from <table> <joins> where ...}: the ids of the rows that match. */
    private String matching(Condition<E> condition, List<Object> params) {
        String joined = joinSql(joins, params);
        return "select " + root(model.id().column()) + " from " + model.table() + joined + whereSql(condition, params);
    }

    private String joinSql(List<Join<E>> list, List<Object> params) {
        StringBuilder out = new StringBuilder();
        for (Join<E> j : list) {
            Relation<E, ?> r = j.relation();
            out.append(j.left() ? " left join " : " join ").append(r.table()).append(' ').append(r.alias())
                .append(" on ").append(r.alias()).append('.').append(r.targetColumn()).append(" = ").append(root(r.rootColumn()));
            if (r.tenantColumn() != null) {
                String current = scope.get();
                if (current != null) {
                    out.append(" and ").append(r.alias()).append('.').append(r.tenantColumn()).append(" = ?");
                    params.add(r.tenant(current));
                }
            }
            if (r.deletedColumn() != null) {
                out.append(" and ").append(r.alias()).append('.').append(r.deletedColumn()).append(" is null");
            }
        }
        return out.toString();
    }

    /**
     * {@code exists (select 1 from <table> <alias> where <alias>.<key> = <root>.<key> and ...)}:
     * the related table's tenant and soft-delete filters, then the condition on its own columns.
     */
    private String exists(Condition.Exists x, List<Object> params) {
        Relation<?, ?> r = x.relation();
        String alias = r.alias();
        StringBuilder out = new StringBuilder(x.negated() ? "not exists (select 1 from " : "exists (select 1 from ");
        out.append(r.table()).append(' ').append(alias).append(" where ").append(alias).append('.').append(r.targetColumn())
            .append(" = ").append(model.table()).append('.').append(r.rootColumn());
        if (r.tenantColumn() != null) {
            if (scope == null) {
                throw new IllegalStateException(r + " is tenant-scoped, but this select has no current tenant to filter it"
                    + " by. Use the repository's select(), which has one.");
            }
            String current = scope.get();
            if (current != null) {
                out.append(" and ").append(alias).append('.').append(r.tenantColumn()).append(" = ?");
                params.add(r.tenant(current));
            }
        }
        if (r.deletedColumn() != null) {
            out.append(" and ").append(alias).append('.').append(r.deletedColumn()).append(" is null");
        }
        if (!x.inner().isAlways()) {
            out.append(" and (").append(x.inner().render(new Condition.Renderer() {
                @Override
                public String column(Condition.Col c) {
                    if (c.via() != null) {
                        throw new IllegalStateException(r + ".exists(...) takes a condition on the related table's own"
                            + " columns, not " + c.describe() + ". Write that query with @Query.");
                    }
                    return alias + "." + c.column();
                }

                @Override
                public String exists(Condition.Exists nested, List<Object> ignored) {
                    throw new IllegalStateException(r + ".exists(...) can't hold another exists(...). Write that query with"
                        + " @Query.");
                }
            }, params)).append(')');
        }
        return out.append(')').toString();
    }

    private String whereSql(Condition<E> condition, List<Object> params) {
        Object tenantValue = currentTenant();
        boolean live = model.deletedColumn() != null && !withDeleted;
        String sql = condition.isAlways() ? null : condition.render(renderer, params);
        if (tenantValue == null && !live) {
            return sql == null ? "" : " where " + sql;
        }
        StringBuilder out = new StringBuilder(" where ");
        if (sql != null) {
            out.append('(').append(sql).append(") and ");
        }
        if (tenantValue != null) {
            out.append(root(model.tenantColumn())).append(" = ? and ");
            params.add(tenantValue);
        }
        if (live) {
            out.append(root(model.deletedColumn())).append(" is null and ");
        }
        out.setLength(out.length() - " and ".length());
        return out.toString();
    }

    /** The order, ending with the id so it's total; the id follows the last column's direction. */
    private List<Ordering<E>> keys() {
        String id = model.id().column();
        for (Ordering<E> o : orders) {
            Relation<?, ?> via = o.property().via();
            if (via != null && !via.single()) {
                throw new IllegalStateException("Can't order " + model.entity() + " by " + o.property() + ": one "
                    + model.entity() + " has many. Order by " + model.entity() + "'s columns, or by a to-one relation's.");
            }
        }
        for (Ordering<E> o : orders) {
            if (o.property().via() == null && o.property().column().equals(id)) {
                return orders;
            }
        }
        List<Ordering<E>> keys = new ArrayList<>(orders.size() + 1);
        keys.addAll(orders);
        keys.add(new Ordering<>(model.id(), !orders.isEmpty() && orders.getLast().descending()));
        return keys;
    }

    private String orderSql(List<Ordering<E>> keys) {
        StringBuilder out = new StringBuilder(" order by ");
        for (int i = 0; i < keys.size(); i++) {
            Ordering<E> k = keys.get(i);
            out.append(i == 0 ? "" : ", ").append(column(k.property().col())).append(k.descending() ? " desc" : "");
        }
        return out.toString();
    }

    /**
     * Rows after {@code values} in the order of {@code keys}: a row comparison when every key goes
     * the same way, which an index on those columns serves; otherwise the expanded OR.
     */
    private static <E> Condition<E> after(List<Ordering<E>> keys, List<Object> values) {
        boolean descending = keys.getFirst().descending();
        boolean sameWay = true;
        for (Ordering<E> k : keys) {
            sameWay &= k.descending() == descending;
        }
        if (sameWay) {
            List<Object> parts = new ArrayList<>();
            parts.add("(");
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) {
                    parts.add(", ");
                }
                parts.add(keys.get(i).property().col());
            }
            StringBuilder marks = new StringBuilder(descending ? ") < (" : ") > (");
            for (int i = 0; i < keys.size(); i++) {
                marks.append(i == 0 ? "?" : ", ?");
            }
            parts.add(marks.append(')').toString());
            return Condition.of(parts, values);
        }
        List<Object> parts = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        parts.add("(");
        for (int i = 0; i < keys.size(); i++) {
            parts.add(i == 0 ? "(" : " or (");
            for (int j = 0; j < i; j++) {
                parts.add(keys.get(j).property().col());
                parts.add(" = ? and ");
                params.add(values.get(j));
            }
            parts.add(keys.get(i).property().col());
            parts.add(keys.get(i).descending() ? " < ?)" : " > ?)");
            params.add(values.get(i));
        }
        parts.add(")");
        return Condition.of(parts, params);
    }

    // ------------------------------------------------------------------ cursors

    private static final char SEPARATOR = '\u0000';   // Postgres text can't contain NUL

    /**
     * Which table and order a cursor belongs to, so one from another query is refused: the hash
     * of {@code table:column desc,column}, computed without building that text.
     */
    private String fingerprint(List<Ordering<E>> keys) {
        int h = hash(0, model.table());
        h = 31 * h + ':';
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                h = 31 * h + ',';
            }
            h = hash(h, keys.get(i).property().column());
            if (keys.get(i).descending()) {
                h = hash(h, " desc");
            }
        }
        return Integer.toHexString(h);
    }

    /** {@link String#hashCode()} continued from {@code h}. */
    private static int hash(int h, String s) {
        for (int i = 0; i < s.length(); i++) {
            h = 31 * h + s.charAt(i);
        }
        return h;
    }

    private String encode(List<Ordering<E>> keys, E row) {
        StringBuilder s = new StringBuilder(fingerprint(keys));
        for (Ordering<E> key : keys) {
            Object value = key.property().get(row);
            if (value == null) {
                throw new DataException("Can't make a cursor after a " + model.entity() + " whose " + key.property().name()
                    + " is null. Keyset pagination orders by columns that are never null; order by another column, or use"
                    + " page().", null);
            }
            s.append(SEPARATOR).append(Property.text(value));
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.toString().getBytes(StandardCharsets.UTF_8));
    }

    private List<Object> decode(List<Ordering<E>> keys, String cursor) {
        String text;
        try {
            text = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw invalidCursor();
        }
        String[] parts = text.split(String.valueOf(SEPARATOR), -1);
        if (parts.length != keys.size() + 1) {
            throw invalidCursor();
        }
        if (!parts[0].equals(fingerprint(keys))) {
            throw HttpStatusException.badRequest("This cursor belongs to a different query or order of " + model.entity()
                + ". Start again from the first page, without a cursor.");
        }
        List<Object> values = new ArrayList<>(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            try {
                values.add(keys.get(i).property().bindText(parts[i + 1]));
            } catch (RuntimeException e) {
                throw invalidCursor();
            }
        }
        return values;
    }

    private HttpStatusException invalidCursor() {
        return HttpStatusException.badRequest("This cursor isn't valid. Pass the next cursor from the previous page as"
            + " it was, or start from the first page without one.");
    }
}
