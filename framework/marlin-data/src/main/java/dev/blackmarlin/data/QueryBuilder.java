package dev.blackmarlin.data;

import dev.blackmarlin.core.http.HttpStatusException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A query builder with TypeORM's method names and strings, from a repository's
 * {@code createQueryBuilder("user")}:
 *
 * <pre>{@code
 * List<User> found = users.createQueryBuilder("user")
 *     .where("user.name = :name", Map.of("name", name))
 *     .andWhere("user.createdAt > :since", Map.of("since", since))
 *     .orderBy("user.id", "DESC")
 *     .skip(5)
 *     .take(10)
 *     .getMany();
 * }</pre>
 *
 * <p>Each {@code alias.property} names a generated property and each {@code :name} a bound value, so
 * the strings become the query {@link Select} runs: the same SQL, tenant and soft-delete filters, and
 * query log. A string can't carry a {@code ;}, a comment or a {@code ?}, so no value changes the SQL.
 * The strings are read when the query runs, when every parameter is known, and a mistake fails with
 * the fix; the build checks constant strings too.
 *
 * <p>One difference from TypeORM: an entity is a record with no relation fields, so
 * {@code leftJoinAndSelect} loads the joined rows into a result shape the repository declares,
 * named at the end: {@code getMany(UserWithPhotos.class)}.
 *
 * <p>A builder can run more than once, such as {@code getMany()} then {@code getCount()}; don't
 * share it between threads.
 */
public final class QueryBuilder<E> implements WhereExpressionBuilder {

    /** {@link #getManyAndCount()}'s result: TypeORM's {@code [items, count]}. */
    public record ManyAndCount<T>(List<T> items, long count) {
        public ManyAndCount {
            items = List.copyOf(items);
        }
    }

    /** {@link #getQueryAndParameters()}'s result: the SQL with {@code ?}s, and their values in order. */
    public record Query(String sql, List<Object> parameters) {
        public Query {
            parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
        }
    }

    private record Join<E>(String alias, Relation<E, ?> relation, boolean left, boolean selected, String method) {
    }

    private record Selection(String text, String alias, String call) {
    }

    private record Order(String text, boolean descending, String call) {
    }

    /**
     * A selected value: its SQL parts, its label, the property it reads if it's one, and the name a
     * record component takes it by: the name given, or the property's.
     */
    private record Column<E>(List<Object> parts, String label, boolean quoted, Property<E, ?> property, boolean aggregate,
                             String call, String name) {
    }

    /** The SQL a raw query runs, the select it came from, and its values. */
    private record Rendered<E>(Select<E> select, String sql, List<Object> params) {
    }

    private final CrudRepository<E, ?> repository;
    private final TableModel<E> model;
    private final String alias;
    private final List<Join<E>> joins = new ArrayList<>();
    private final Wheres wheres = new Wheres("where");
    private final Wheres havings = new Wheres("having");
    private final Map<String, Object> parameters = new LinkedHashMap<>();
    private final List<Selection> selections = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();
    private final List<Order> orders = new ArrayList<>();
    private Integer limit;
    private Long offset;
    private boolean distinct;
    private boolean withDeleted;
    private String lock;
    private String lockCall;
    private String onLocked;
    private String onLockedCall;

    QueryBuilder(CrudRepository<E, ?> repository, String alias) {
        this.repository = repository;
        this.model = repository.select().model();
        this.alias = QueryText.name(alias, "createQueryBuilder(\"" + alias + "\")");
    }

    // ------------------------------------------------------------------ joins

    /** Joins a relation, such as {@code innerJoin("user.photos", "photo")}: rows without one are left out. */
    public QueryBuilder<E> innerJoin(String path, String joinAlias) {
        return join(path, joinAlias, false, false, "innerJoin");
    }

    /** Joins a relation, keeping rows without one: its properties read as null. */
    public QueryBuilder<E> leftJoin(String path, String joinAlias) {
        return join(path, joinAlias, true, false, "leftJoin");
    }

    /** {@link #innerJoin}, and loads the related rows into the record {@link #getMany(Class)} names. */
    public QueryBuilder<E> innerJoinAndSelect(String path, String joinAlias) {
        return join(path, joinAlias, false, true, "innerJoinAndSelect");
    }

    /** {@link #leftJoin}, and loads the related rows into the record {@link #getMany(Class)} names. */
    public QueryBuilder<E> leftJoinAndSelect(String path, String joinAlias) {
        return join(path, joinAlias, true, true, "leftJoinAndSelect");
    }

    private QueryBuilder<E> join(String path, String joinAlias, boolean left, boolean selected, String method) {
        String call = method + "(\"" + path + "\", \"" + joinAlias + "\")";
        int dot = path == null ? -1 : path.indexOf('.');
        if (dot < 0) {
            throw new IllegalArgumentException(call + " needs a path, alias.relation, such as \"" + alias + "."
                + (model.relations().isEmpty() ? "orders" : model.relations().getFirst().name()) + "\".");
        }
        String from = path.substring(0, dot);
        String name = path.substring(dot + 1);
        if (!from.equals(alias)) {
            boolean joined = joins.stream().anyMatch(j -> j.alias().equals(from));
            throw new IllegalArgumentException(call + (joined ? " joins from " + from + ", a joined table. Joins start from "
                + alias + "; write a query that goes further with @Query." : ": " + from + " isn't an alias here. Start the"
                + " path from " + alias + ", as in \"" + alias + "." + name + "\"."));
        }
        Relation<E, ?> relation = null;
        for (Relation<E, ?> r : model.relations()) {
            if (r.name().equals(name)) {
                relation = r;
            }
        }
        if (relation == null) {
            List<String> names = model.relations().stream().map(Relation::name).toList();
            throw new IllegalArgumentException(call + ": " + model.entity() + " has no relation " + name + "."
                + (names.isEmpty() ? " Relations come from foreign keys to or from its table, and it has none."
                : QueryText.closest(name, names, alias + ".") + " Its relations, from foreign keys: "
                + String.join(", ", names) + "."));
        }
        QueryText.name(joinAlias, call);
        if (joinAlias.equals(alias) || joins.stream().anyMatch(j -> j.alias().equals(joinAlias))) {
            throw new IllegalArgumentException(call + " uses the alias " + joinAlias + " twice. Give each join its own.");
        }
        for (Join<E> j : joins) {
            if (j.relation() == relation) {
                throw new IllegalArgumentException(call + " joins " + path + " again, as " + j.alias() + ". Join it once.");
            }
        }
        joins.add(new Join<>(joinAlias, relation, left, selected, method));
        return this;
    }

    // ------------------------------------------------------------------ where

    /** Sets the condition, replacing earlier ones: {@code where("user.name = :name", Map.of("name", name))}. */
    @Override
    public QueryBuilder<E> where(String condition, Map<String, ?> parameters) {
        wheres.add(null, "where", condition, parameters);
        return this;
    }

    @Override
    public QueryBuilder<E> where(String condition) {
        return where(condition, null);
    }

    @Override
    public QueryBuilder<E> where(Brackets brackets) {
        wheres.add(null, "where", brackets);
        return this;
    }

    @Override
    public QueryBuilder<E> andWhere(String condition, Map<String, ?> parameters) {
        wheres.add("and", "andWhere", condition, parameters);
        return this;
    }

    @Override
    public QueryBuilder<E> andWhere(String condition) {
        return andWhere(condition, null);
    }

    @Override
    public QueryBuilder<E> andWhere(Brackets brackets) {
        wheres.add("and", "andWhere", brackets);
        return this;
    }

    @Override
    public QueryBuilder<E> orWhere(String condition, Map<String, ?> parameters) {
        wheres.add("or", "orWhere", condition, parameters);
        return this;
    }

    @Override
    public QueryBuilder<E> orWhere(String condition) {
        return orWhere(condition, null);
    }

    @Override
    public QueryBuilder<E> orWhere(Brackets brackets) {
        wheres.add("or", "orWhere", brackets);
        return this;
    }

    /** A value for {@code :name}, for a condition added elsewhere. */
    public QueryBuilder<E> setParameter(String name, Object value) {
        parameters.put(QueryText.name(name, "setParameter(\"" + name + "\", ...)"), value);
        return this;
    }

    /** Values for several {@code :name}s. */
    public QueryBuilder<E> setParameters(Map<String, ?> values) {
        for (Map.Entry<String, ?> e : values.entrySet()) {
            setParameter(e.getKey(), e.getValue());
        }
        return this;
    }

    // ------------------------------------------------------------------ select, group, order

    /**
     * What to read, replacing earlier selects: {@code select("user")} for whole rows, or values
     * for {@link #getRawMany()} and {@link #getMany(Class)}: {@code select("user.name")}.
     */
    public QueryBuilder<E> select(String selection) {
        selections.clear();
        return addSelect(selection);
    }

    /** One value under a name: {@code select("SUM(order.total)", "total")}. */
    public QueryBuilder<E> select(String selection, String name) {
        selections.clear();
        return addSelect(selection, name);
    }

    /** Several values: {@code select(List.of("user.id", "user.name"))}. */
    public QueryBuilder<E> select(List<String> selection) {
        selections.clear();
        return addSelect(selection);
    }

    public QueryBuilder<E> addSelect(String selection) {
        selections.add(new Selection(selection, null, "addSelect(\"" + selection + "\")"));
        return this;
    }

    public QueryBuilder<E> addSelect(String selection, String name) {
        String call = "addSelect(\"" + selection + "\", \"" + name + "\")";
        selections.add(new Selection(selection, QueryText.name(name, call), call));
        return this;
    }

    public QueryBuilder<E> addSelect(List<String> selection) {
        for (String s : selection) {
            addSelect(s);
        }
        return this;
    }

    /** Groups rows, replacing earlier groupings: {@code groupBy("order.status")}. */
    public QueryBuilder<E> groupBy(String group) {
        groups.clear();
        return addGroupBy(group);
    }

    public QueryBuilder<E> addGroupBy(String group) {
        groups.add(group);
        return this;
    }

    /** Filters groups, replacing earlier conditions: {@code having("SUM(order.total) > :min", Map.of("min", min))}. */
    public QueryBuilder<E> having(String condition, Map<String, ?> parameters) {
        havings.add(null, "having", condition, parameters);
        return this;
    }

    public QueryBuilder<E> having(String condition) {
        return having(condition, null);
    }

    public QueryBuilder<E> andHaving(String condition, Map<String, ?> parameters) {
        havings.add("and", "andHaving", condition, parameters);
        return this;
    }

    public QueryBuilder<E> andHaving(String condition) {
        return andHaving(condition, null);
    }

    public QueryBuilder<E> orHaving(String condition, Map<String, ?> parameters) {
        havings.add("or", "orHaving", condition, parameters);
        return this;
    }

    public QueryBuilder<E> orHaving(String condition) {
        return orHaving(condition, null);
    }

    /** Orders by one value, ascending, replacing earlier orders. */
    public QueryBuilder<E> orderBy(String sort) {
        return orderBy(sort, "ASC");
    }

    /** Orders by one value, replacing earlier orders: {@code orderBy("user.id", "DESC")}. */
    public QueryBuilder<E> orderBy(String sort, String order) {
        orders.clear();
        return addOrderBy(sort, order);
    }

    public QueryBuilder<E> addOrderBy(String sort) {
        return addOrderBy(sort, "ASC");
    }

    /** Orders by another value, after the earlier ones. */
    public QueryBuilder<E> addOrderBy(String sort, String order) {
        String call = "orderBy(\"" + sort + "\", \"" + order + "\")";
        String direction = order == null ? "" : order.toUpperCase(Locale.ROOT);
        if (!direction.equals("ASC") && !direction.equals("DESC")) {
            throw new IllegalArgumentException(call + " takes \"ASC\" or \"DESC\".");
        }
        orders.add(new Order(sort, direction.equals("DESC"), call));
        return this;
    }

    /** Skips {@code rows} rows, for a page. */
    public QueryBuilder<E> skip(int rows) {
        return offset(rows);
    }

    /** At most {@code rows} rows, for a page. */
    public QueryBuilder<E> take(int rows) {
        return limit(rows);
    }

    public QueryBuilder<E> limit(int rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("take and limit can't be negative: " + rows + ".");
        }
        limit = rows;
        return this;
    }

    public QueryBuilder<E> offset(long rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("skip and offset can't be negative: " + rows + ".");
        }
        offset = rows;
        return this;
    }

    /** Leaves out repeated rows of the selected values. */
    public QueryBuilder<E> distinct() {
        return distinct(true);
    }

    public QueryBuilder<E> distinct(boolean distinct) {
        this.distinct = distinct;
        return this;
    }

    /** Includes soft-deleted rows. */
    public QueryBuilder<E> withDeleted() {
        if (model.deletedColumn() == null) {
            throw new IllegalStateException(model.entity() + " has no @DeletedAt component, so there are no deleted rows to"
                + " include. Remove withDeleted().");
        }
        withDeleted = true;
        return this;
    }

    // ------------------------------------------------------------------ locks

    /**
     * Locks the rows read until the transaction ends: {@code "pessimistic_write"} is
     * {@code for update}, {@code "pessimistic_read"} {@code for share}, and
     * {@code "for_no_key_update"} and {@code "for_key_share"} what they say. Run it in a transaction.
     */
    public QueryBuilder<E> setLock(String mode) {
        String call = "setLock(\"" + mode + "\")";
        lock = switch (mode == null ? "" : mode) {
            case "pessimistic_read" -> "for share";
            case "pessimistic_write" -> "for update";
            case "for_no_key_update" -> "for no key update";
            case "for_key_share" -> "for key share";
            case "pessimistic_partial_write" -> {
                onLocked = " skip locked";
                onLockedCall = call;
                yield "for update";
            }
            case "pessimistic_write_or_fail" -> {
                onLocked = " nowait";
                onLockedCall = call;
                yield "for update";
            }
            case "optimistic" -> throw new IllegalArgumentException(call + ": marlin-data checks a @Version on every"
                + " update(entity) and answers 409 when the row changed. Remove setLock, or lock the rows with"
                + " \"pessimistic_write\".");
            case "dirty_read" -> throw new IllegalArgumentException(call + ": Postgres never reads uncommitted rows."
                + " Remove setLock.");
            default -> throw new IllegalArgumentException(call + " isn't a lock. Use \"pessimistic_write\","
                + " \"pessimistic_read\", \"for_no_key_update\" or \"for_key_share\".");
        };
        lockCall = call;
        return this;
    }

    /** What a lock does about rows others hold: {@code "skip_locked"} leaves them out, {@code "nowait"} fails. */
    public QueryBuilder<E> setOnLocked(String behaviour) {
        String call = "setOnLocked(\"" + behaviour + "\")";
        onLocked = switch (behaviour == null ? "" : behaviour) {
            case "skip_locked" -> " skip locked";
            case "nowait" -> " nowait";
            default -> throw new IllegalArgumentException(call + " takes \"skip_locked\" or \"nowait\".");
        };
        onLockedCall = call;
        return this;
    }

    // ------------------------------------------------------------------ entity rows

    /** The matching rows. */
    public List<E> getMany() {
        wholeRows("getMany()");
        return rows(values()).list();
    }

    /**
     * The matching rows as a record the repository declares: a result shape after
     * {@code leftJoinAndSelect}, such as {@code UserWithPhotos(User user, List<Photo> photos)}, or
     * the selected values by name, such as {@code UserName(UUID id, String name)} after
     * {@code select(List.of("user.id", "user.name"))}.
     */
    public <R extends Record> List<R> getMany(Class<R> type) {
        if (loads() != null) {
            grouped("getMany(" + type.getSimpleName() + ".class)");
            return rows(values()).into(type).list();
        }
        Projection.Shape<R> shape = repository.select(type).shape();
        Rendered<E> r = render(shapeColumns(shape), limit);
        return r.select().db().query(r.sql(), shape.mapper(), r.params().toArray());
    }

    /** The first matching row; TypeORM's {@code null} is {@link Optional#empty()}. */
    public Optional<E> getOne() {
        wholeRows("getOne()");
        return rows(values()).first();
    }

    /** The first matching row, or 404. */
    public E getOneOrFail() {
        return getOne().orElseThrow(() -> HttpStatusException.notFound("No " + model.entity() + " matches this query."));
    }

    /** The matching rows, as {@link #take} and {@link #skip} pick them, and how many match in all. */
    public ManyAndCount<E> getManyAndCount() {
        wholeRows("getManyAndCount()");
        Select<E> select = rows(values());
        List<E> items = select.list();
        return new ManyAndCount<>(items, select.total());
    }

    /** How many rows match. */
    public long getCount() {
        unlocked("getCount()");
        grouped("getCount()");
        return select(values()).count();
    }

    /** Whether any row matches. */
    public boolean getExists() {
        unlocked("getExists()");
        grouped("getExists()");
        return select(values()).exists();
    }

    // ------------------------------------------------------------------ raw rows

    /**
     * The selected values of each row, keyed by their names: {@code user_name} for
     * {@code select("user.name")}, as TypeORM keys them, or the name given. Without a select, every
     * column of the entity and of each {@code ...AndSelect} join.
     */
    public List<Map<String, Object>> getRawMany() {
        List<Column<E>> columns = rawColumns(values());
        Rendered<E> r = render(columns, limit);
        return r.select().db().query(r.sql(), row -> {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Column<E> c : columns) {
                out.put(c.label(), c.property() != null ? c.property().read(row, c.label()) : row.getObject(c.label()));
            }
            return Collections.unmodifiableMap(out);
        }, r.params().toArray());
    }

    /** The first row's values. */
    public Optional<Map<String, Object>> getRawOne() {
        Integer saved = limit;
        limit = 1;
        try {
            return getRawMany().stream().findFirst();
        } finally {
            limit = saved;
        }
    }

    // ------------------------------------------------------------------ SQL

    /** The SQL {@link #getMany()} or {@link #getRawMany()} runs, with {@code ?} for each value. */
    public String getSql() {
        return getQueryAndParameters().sql();
    }

    /** The SQL and its values. */
    public Query getQueryAndParameters() {
        List<Object> params = new ArrayList<>();
        if (partial() == null && groups.isEmpty() && havings.isEmpty()) {
            String sql = rows(values()).listSql(params, false);
            return new Query(sql, params);
        }
        Rendered<E> r = render(rawColumns(values()), limit, false);
        return new Query(r.sql(), r.params());
    }

    // ------------------------------------------------------------------ writes

    /**
     * Changes the matching rows: {@code update().set(Map.of("status", SHIPPED)).where("order.id = :id",
     * Map.of("id", id)).execute()}. It starts from this builder's conditions and parameters.
     */
    public WriteQueryBuilder<E> update() {
        return write(WriteQueryBuilder.Kind.UPDATE, "update()");
    }

    /** {@link #update()}, naming the entity as TypeORM does: {@code update(Order.class)}. */
    public WriteQueryBuilder<E> update(Class<?> entity) {
        entity(entity, "update");
        return update();
    }

    /** Deletes the matching rows, also those already soft-deleted. */
    public WriteQueryBuilder<E> delete() {
        return write(WriteQueryBuilder.Kind.DELETE, "delete()");
    }

    /** Marks the matching rows of an entity with {@link DeletedAt} deleted. */
    public WriteQueryBuilder<E> softDelete() {
        return write(WriteQueryBuilder.Kind.SOFT_DELETE, "softDelete()");
    }

    /** Clears the {@link DeletedAt} of the matching soft-deleted rows. */
    public WriteQueryBuilder<E> restore() {
        return write(WriteQueryBuilder.Kind.RESTORE, "restore()");
    }

    private WriteQueryBuilder<E> write(WriteQueryBuilder.Kind kind, String method) {
        if (!joins.isEmpty()) {
            throw new IllegalStateException(method + " changes " + model.entity() + "'s own rows, but this builder joins "
                + joins.getFirst().alias() + ". Start from createQueryBuilder(\"" + alias + "\") without joins, or use the"
                + " typed update().join(...).");
        }
        return new WriteQueryBuilder<>(repository, model, alias, kind, method, wheres.copy(), parameters);
    }

    void entity(Class<?> entity, String method) {
        if (!entity.getSimpleName().equals(model.entity())) {
            throw new IllegalArgumentException(method + "(" + entity.getSimpleName() + ".class) on " + model.entity()
                + "'s query builder. Start from " + entity.getSimpleName() + "'s repository.");
        }
    }

    // ------------------------------------------------------------------ building the select

    /** Every parameter: those given with the conditions, then {@link #setParameter}'s. */
    private Map<String, Object> values() {
        Map<String, Object> out = new LinkedHashMap<>(wheres.params());
        out.putAll(havings.params());
        out.putAll(parameters);
        return out;
    }

    /** The joins, the where condition, the soft-delete choice and the lock, on a new {@link Select}. */
    private Select<E> select(Map<String, ?> values) {
        Select<E> select = repository.select();
        for (Join<E> j : joins) {
            if (j.left()) {
                select.leftJoin(j.relation());
            } else {
                select.join(j.relation());
            }
        }
        if (withDeleted) {
            select.withDeleted();
        }
        if (!wheres.isEmpty()) {
            select.where(Condition.ofParts(wheres.parts(new Names<>(alias, model, joins, null, false), values)));
        }
        if (lock != null) {
            select.lock(lock, lockCall);
        }
        if (onLocked != null) {
            if (lock == null) {
                throw new IllegalStateException(onLockedCall + " goes with a lock: add setLock(\"pessimistic_write\").");
            }
            select.lockWait(onLocked, onLockedCall);
        }
        return select;
    }

    /** {@link #select}, ordered and limited, for whole rows. */
    private Select<E> rows(Map<String, ?> values) {
        Select<E> select = select(values);
        Names<E> names = new Names<>(alias, model, joins, null, false);
        for (Order o : orders) {
            String[] path = QueryText.path(QueryText.tokens(o.text(), o.call()));
            if (path == null) {
                throw new IllegalStateException(o.call() + " orders whole rows, which order by alias.property. Order by an"
                    + " expression with getRawMany(), or getMany(Record.class) and the values selected.");
            }
            select.orderBy(new Ordering<>(names.property(path[0], path[1], o.call()), o.descending()));
        }
        if (limit != null) {
            select.limit(limit);
        }
        if (offset != null) {
            select.offset(offset);
        }
        return select;
    }

    /** Fails when a whole-row result can't hold what the builder picks. */
    private void wholeRows(String method) {
        grouped(method);
        Selection partial = partial();
        if (partial != null) {
            throw new IllegalStateException(method + " returns whole " + model.entity() + " rows, but " + partial.call()
                + " picks values. Read them with getRawMany(), or getMany(Record.class) with a record of them.");
        }
        Join<E> load = loads();
        if (load != null) {
            String path = alias + "." + load.relation().name();
            String component = load.relation().name();
            throw new IllegalStateException(load.method() + " loads " + path + ", but " + method + " returns "
                + model.entity() + ", which has nowhere to put them. Name a record: getMany(" + model.entity() + "With"
                + Character.toUpperCase(component.charAt(0)) + component.substring(1) + ".class), with a " + component
                + " component; or use " + (load.left() ? "leftJoin" : "innerJoin") + " to filter without loading.");
        }
    }

    private void grouped(String method) {
        if (!groups.isEmpty() || !havings.isEmpty()) {
            throw new IllegalStateException(method + " reads rows, but groupBy(...) and having(...) make groups. Read the"
                + " groups with getRawMany(), or getMany(Record.class) with a record of the selected values.");
        }
    }

    private void unlocked(String method) {
        if (lock != null) {
            throw new IllegalStateException(method + " can't lock rows: Postgres locks the rows a select returns. Remove "
                + lockCall + ", or lock the rows with getMany() first.");
        }
    }

    /** The first {@code ...AndSelect} join, or one {@code addSelect("photo")} names; {@code null} when none. */
    private Join<E> loads() {
        for (Join<E> j : joins) {
            if (j.selected() || selections.stream().anyMatch(s -> s.text().equals(j.alias()))) {
                return j;
            }
        }
        return null;
    }

    /** The first selection of a value rather than an alias, or {@code null}. */
    private Selection partial() {
        for (Selection s : selections) {
            if (!s.text().equals(alias) && joins.stream().noneMatch(j -> j.alias().equals(s.text()))) {
                return s;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ raw queries

    /** The values {@link #getRawMany()} reads, keyed as TypeORM keys them. */
    private List<Column<E>> rawColumns(Map<String, ?> values) {
        List<Column<E>> out = new ArrayList<>();
        Names<E> names = new Names<>(alias, model, joins, null, false);
        if (selections.isEmpty() || selections.stream().anyMatch(s -> s.text().equals(alias))) {
            for (Property<E, ?> p : model.properties()) {
                out.add(new Column<>(List.of(p.col()), alias + "_" + p.name(), true, p, false, "select(\"" + alias + "\")",
                    p.name()));
            }
        }
        for (Join<E> j : joins) {
            if (j.selected() || selections.stream().anyMatch(s -> s.text().equals(j.alias()))) {
                for (Property<E, ?> p : j.relation().properties()) {
                    out.add(new Column<>(List.of(p.col()), j.alias() + "_" + p.name(), true, p, false, j.method(),
                        j.alias() + "_" + p.name()));
                }
            }
        }
        for (Selection s : selections) {
            if (s.text().equals(alias) || joins.stream().anyMatch(j -> j.alias().equals(s.text()))) {
                continue;
            }
            List<QueryText.Token> tokens = QueryText.tokens(s.text(), s.call());
            String[] path = QueryText.path(tokens);
            if (path != null) {
                Property<E, ?> p = names.property(path[0], path[1], s.call());
                out.add(new Column<>(List.of(p.col()), s.alias() != null ? s.alias() : path[0] + "_" + path[1], true, p,
                    false, s.call(), s.alias() != null ? s.alias() : path[1]));
            } else if (s.alias() == null) {
                throw new IllegalArgumentException(s.call() + " needs a name for its value: addSelect(\"" + s.text()
                    + "\", \"total\").");
            } else {
                out.add(new Column<>(QueryText.parts(tokens, names, values, s.call()), s.alias(), true, null,
                    QueryText.aggregates(tokens), s.call(), s.alias()));
            }
        }
        Set<String> labels = new LinkedHashSet<>();
        for (Column<E> c : out) {
            if (!labels.add(c.label())) {
                throw new IllegalArgumentException("Two selected values are named " + c.label() + ". Select it once, or"
                    + " name one: addSelect(\"...\", \"other\").");
            }
        }
        return out;
    }

    /** The values {@link #getMany(Class)} reads into {@code shape}: the selected values by name, or its columns. */
    private <R> List<Column<E>> shapeColumns(Projection.Shape<R> shape) {
        List<Column<E>> out = new ArrayList<>();
        if (partial() == null) {
            if (shape.columns() == null) {
                throw new IllegalStateException(shape.name() + "'s components aren't all columns of " + model.entity()
                    + ". Select each by its name, as in addSelect(\"COUNT(photo.id)\", \"" + shape.components().getLast()
                    + "\").");
            }
            for (int i = 0; i < shape.columns().size(); i++) {
                out.add(new Column<>(List.of(new Condition.Col(null, shape.columns().get(i), shape.components().get(i))),
                    shape.labels().get(i), false, null, false, shape.name(), shape.components().get(i)));
            }
            return out;
        }
        Map<String, Column<E>> byName = new LinkedHashMap<>();
        for (Column<E> c : rawColumns(values())) {
            if (byName.put(c.name(), c) != null) {
                throw new IllegalStateException("Two selected values are named " + c.name() + ". Select it once, or name"
                    + " one: addSelect(\"...\", \"other\").");
            }
        }
        for (int i = 0; i < shape.components().size(); i++) {
            String component = shape.components().get(i);
            Column<E> c = byName.remove(component);
            if (c == null) {
                throw new IllegalStateException(shape.name() + "." + component + " has no selected value. Add"
                    + " addSelect(\"" + alias + "." + component + "\"), or name a value after it: addSelect(\"...\", \""
                    + component + "\").");
            }
            out.add(new Column<>(c.parts(), shape.labels().get(i), false, c.property(), c.aggregate(), c.call(), component));
        }
        if (!byName.isEmpty()) {
            Column<E> extra = byName.values().iterator().next();
            throw new IllegalStateException(extra.call() + " isn't a component of " + shape.name() + ". Remove it, or name"
                + " it after one of " + String.join(", ", shape.components()) + ".");
        }
        return out;
    }

    private Rendered<E> render(List<Column<E>> columns, Integer rows) {
        return render(columns, rows, true);
    }

    /**
     * {@code select <values> from ... group by ... having ... order by ...}: the values first, then
     * {@link Select#from}'s joins and filters, so the parameters stay in the order of their {@code ?}s.
     */
    private Rendered<E> render(List<Column<E>> columns, Integer rows, boolean check) {
        Map<String, ?> values = values();
        Select<E> select = select(values);
        Map<String, String> labels = new LinkedHashMap<>();
        for (Column<E> c : columns) {
            labels.put(c.label(), c.quoted() ? '"' + c.label() + '"' : c.label());
        }
        Names<E> named = new Names<>(alias, model, joins, labels, false);
        Names<E> plain = new Names<>(alias, model, joins, null, false);
        List<Condition<E>> grouping = new ArrayList<>();
        for (String g : groups) {
            String call = "groupBy(\"" + g + "\")";
            grouping.add(Condition.ofParts(QueryText.parts(QueryText.tokens(g, call), named, values, call)));
        }
        Condition<E> having = havings.isEmpty() ? Condition.always() : Condition.ofParts(havings.parts(plain, values));
        List<Condition<E>> ordering = new ArrayList<>();
        for (Order o : orders) {
            ordering.add(Condition.ofParts(QueryText.parts(QueryText.tokens(o.text(), o.call()), named, values, o.call())));
        }
        Set<Relation<?, ?>> read = new LinkedHashSet<>();
        for (Column<E> c : columns) {
            read.addAll(Condition.<E>ofParts(c.parts()).relations());
        }
        for (Condition<E> c : grouping) {
            read.addAll(c.relations());
        }
        for (Condition<E> c : ordering) {
            read.addAll(c.relations());
        }
        read.addAll(having.relations());

        List<Object> params = new ArrayList<>();
        List<String> selected = new ArrayList<>();
        StringBuilder sql = new StringBuilder(distinct ? "select distinct " : "select ");
        for (int i = 0; i < columns.size(); i++) {
            Column<E> c = columns.get(i);
            String expression = select.condition(Condition.ofParts(c.parts()), params);
            selected.add(expression);
            sql.append(i == 0 ? "" : ", ").append(expression).append(" as ").append(labels.get(c.label()));
        }
        sql.append(select.from(read, params));
        List<String> groupSql = new ArrayList<>();
        for (Condition<E> g : grouping) {
            groupSql.add(select.condition(g, params));
        }
        boolean aggregated = !groupSql.isEmpty() || columns.stream().anyMatch(Column::aggregate);
        if (aggregated) {
            for (int i = 0; i < columns.size(); i++) {
                Column<E> c = columns.get(i);
                if (c.parts().size() == 1 && c.parts().getFirst() instanceof Condition.Col col && !c.aggregate()
                    && !groupSql.contains(selected.get(i))) {
                    String path = col.via() == null ? alias + "." + col.name() : aliasOf(col.via()) + "." + col.name();
                    throw new IllegalStateException(c.call() + " reads " + path + ", which isn't grouped or aggregated. Add"
                        + " addGroupBy(\"" + path + "\"), or aggregate it, as in MAX(" + path + ").");
                }
            }
        }
        if (!groupSql.isEmpty()) {
            sql.append(" group by ").append(String.join(", ", groupSql));
        }
        if (!having.isAlways()) {
            sql.append(" having ").append(select.condition(having, params));
        }
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < ordering.size(); i++) {
            String key = select.condition(ordering.get(i), params);
            if (distinct && !selected.contains(key) && !labels.containsValue(key)) {
                throw new IllegalStateException(orders.get(i).call() + ": a distinct select orders by its values. Order by"
                    + " a selected one, or remove distinct().");
            }
            keys.add(key + (orders.get(i).descending() ? " desc" : ""));
        }
        boolean descending = !orders.isEmpty() && orders.getLast().descending();
        List<String> ties = !groupSql.isEmpty() ? groupSql : aggregated ? List.of() : distinct ? selected
            : List.of(select.root(model.id().column()));
        for (String tie : ties) {
            if (keys.stream().noneMatch(k -> k.equals(tie) || k.equals(tie + " desc"))) {
                keys.add(tie + (descending ? " desc" : ""));
            }
        }
        if (!keys.isEmpty()) {
            sql.append(" order by ").append(String.join(", ", keys));
        }
        if (rows != null) {
            sql.append(" limit ?");
            params.add(rows);
        }
        if (offset != null && offset > 0) {
            sql.append(" offset ?");
            params.add(offset);
        }
        if (lock != null && (aggregated || distinct)) {
            throw new IllegalStateException(lockCall + " can't lock grouped or distinct values: Postgres locks rows one by"
                + " one. Remove it, or lock the rows with getMany().");
        }
        sql.append(select.lockSql(check));
        return new Rendered<>(select, sql.toString(), params);
    }

    private String aliasOf(Relation<?, ?> relation) {
        for (Join<E> j : joins) {
            if (j.relation() == relation) {
                return j.alias();
            }
        }
        return relation.name();
    }

    // ------------------------------------------------------------------ names

    /** What the strings' names mean: the root alias, the joins' aliases, and selected values' names. */
    static final class Names<E> implements QueryText.Scope {

        private final String alias;
        private final TableModel<E> model;
        private final List<Join<E>> joins;
        private final Map<String, String> selected;
        private final boolean bare;

        private Names(String alias, TableModel<E> model, List<Join<E>> joins, Map<String, String> selected, boolean bare) {
            this.alias = alias;
            this.model = model;
            this.joins = joins;
            this.selected = selected;
            this.bare = bare;
        }

        /** For an update or delete: the root alias, and its properties also without it, as in {@code "id = :id"}. */
        static <E> Names<E> writes(String alias, TableModel<E> model) {
            return new Names<>(alias, model, List.of(), null, true);
        }

        @Override
        public Set<String> aliases() {
            Set<String> out = new LinkedHashSet<>();
            out.add(alias);
            for (Join<E> j : joins) {
                out.add(j.alias());
            }
            return out;
        }

        @Override
        public Property<E, ?> property(String name, String propertyName, String call) {
            if (name.equals(alias)) {
                return find(model.properties(), name, propertyName, model.entity(), call);
            }
            for (Join<E> j : joins) {
                if (j.alias().equals(name)) {
                    return find(j.relation().properties(), name, propertyName, alias + "." + j.relation().name(), call);
                }
            }
            throw new IllegalArgumentException(call + " uses " + name + ", which isn't an alias here (" + String.join(", ",
                aliases()) + ")." + (joins.isEmpty() ? " Join it first, as in leftJoin(\"" + alias + ".<relation>\", \""
                + name + "\")." : QueryText.closest(name, aliases(), "")));
        }

        private Property<E, ?> find(List<Property<E, ?>> properties, String name, String propertyName, String owner,
                                    String call) {
            for (Property<E, ?> p : properties) {
                if (p.name().equals(propertyName)) {
                    return p;
                }
            }
            List<String> names = properties.stream().map(Property::name).toList();
            String closest = QueryText.closest(propertyName, names, name + ".");
            throw new IllegalArgumentException(call + ": " + name + "." + propertyName + " isn't a property of " + owner + "."
                + (closest.isEmpty() ? " Its properties: " + String.join(", ", names) + "." : closest));
        }

        @Override
        public String selected(String word) {
            return selected == null ? null : selected.get(word);
        }

        @Override
        public Property<?, ?> bare(String word) {
            if (!bare) {
                return null;
            }
            for (Property<E, ?> p : model.properties()) {
                if (p.name().equals(word)) {
                    return p;
                }
            }
            return null;
        }
    }
}
