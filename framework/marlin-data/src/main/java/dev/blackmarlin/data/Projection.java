package dev.blackmarlin.data;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Some columns of an entity's table, or totals over it, read into a record declared in its
 * repository, from the repository's {@code select(Record.class)}:
 *
 * <pre>{@code
 * public interface Orders extends CrudRepository<Order, UUID> {
 *     record OrderTotal(UUID id, BigDecimal total) {}
 *     record CustomerSpend(UUID customerId, long orders, BigDecimal spent) {}
 * }
 *
 * List<OrderTotal> totals = orders.select(OrderTotal.class)
 *     .where(Order_.status.eq(Status.PAID))
 *     .list();
 *
 * List<CustomerSpend> spend = orders.select(CustomerSpend.class)
 *     .columns(Order_.customerId, Order_.id.count(), Order_.total.sum())
 *     .groupBy(Order_.customerId)
 *     .having(Order_.total.sum().gt(new BigDecimal("100000")))
 *     .orderBy(Order_.total.sum().desc())
 *     .list();
 * }</pre>
 *
 * <p>Without {@link #columns}, each component reads the entity's column of the same name and type.
 * With it, one value per component, in order. The processor writes each record's row mapper,
 * which is why the record is declared in the repository.
 *
 * <p>Rows are filtered as {@link Select} filters them: the current tenant, live rows, and joins.
 * A to-many join whose columns are read gives a row per related row, as in SQL; one used only in
 * {@code where} doesn't repeat rows. Results are ordered by {@link #orderBy}, then by the id; a
 * grouped select by its groups, and a {@link #distinct} one by its columns. Like {@code Select},
 * it's a builder: build it, run it once.
 *
 * @param <E> the entity
 * @param <P> the record
 */
public final class Projection<E, P> {

    /**
     * A record a repository declares, as its generated code describes it.
     *
     * @param name       the record, for messages
     * @param components its components, in order
     * @param labels     the column label each component is read from
     * @param columns    the entity's column for each component by name, or {@code null} when one
     *                   has none
     * @param unmatched  when {@code columns} is null, the message that says which and what to do
     * @param mapper     reads a row into the record
     */
    public record Shape<P>(String name, List<String> components, List<String> labels, List<String> columns, String unmatched,
                           RowMapper<P> mapper) {

        public Shape {
            components = List.copyOf(components);
            labels = List.copyOf(labels);
            columns = columns == null ? null : List.copyOf(columns);
        }
    }

    private final Select<E> select;
    private final Shape<P> shape;
    private List<Expression<E, ?>> columns;
    private final List<Property<E, ?>> groups = new ArrayList<>();
    private Condition<E> having = Condition.always();
    private final List<Ordering<E>> orders = new ArrayList<>();
    private boolean distinct;
    private Integer limit;
    private long offset;

    /** Called by generated repositories. */
    public Projection(Select<E> select, Shape<P> shape) {
        this.select = select;
        this.shape = shape;
    }

    /** The record it reads into, for {@link QueryBuilder#getMany(Class)}. */
    Shape<P> shape() {
        return shape;
    }

    /** Joins the related table, as {@link Select#join} does. */
    public Projection<E, P> join(Relation<E, ?> relation) {
        select.join(relation);
        return this;
    }

    /** Joins the related table, keeping rows without a related row, as {@link Select#leftJoin} does. */
    public Projection<E, P> leftJoin(Relation<E, ?> relation) {
        select.leftJoin(relation);
        return this;
    }

    /** Filters rows before any grouping; several calls must all hold. */
    public Projection<E, P> where(Condition<E> condition) {
        select.where(condition);
        return this;
    }

    /** Includes soft-deleted rows, as {@link Select#withDeleted} does. */
    public Projection<E, P> withDeleted() {
        select.withDeleted();
        return this;
    }

    /**
     * What each component reads, in order: properties, such as {@code Order_.customerId}, and
     * aggregates, such as {@code Order_.total.sum()}.
     */
    @SafeVarargs
    public final Projection<E, P> columns(Expression<E, ?>... values) {
        if (values.length != shape.components().size()) {
            throw new IllegalArgumentException("columns(...) gives " + values.length + " value" + (values.length == 1 ? "" : "s")
                + ", but " + shape.name() + " has " + shape.components().size() + " component"
                + (shape.components().size() == 1 ? "" : "s") + " (" + String.join(", ", shape.components())
                + "). Give one per component, in order.");
        }
        List<Expression<E, ?>> given = new ArrayList<>(values.length);
        for (Expression<E, ?> value : values) {
            given.add(value);
        }
        columns = given;
        return this;
    }

    /** Groups rows by these columns; each other column must be an aggregate. */
    @SafeVarargs
    public final Projection<E, P> groupBy(Property<E, ?>... properties) {
        for (Property<E, ?> property : properties) {
            groups.add(property);
        }
        return this;
    }

    /** Filters groups, usually by an aggregate: {@code having(Order_.total.sum().gt(min))}. */
    public Projection<E, P> having(Condition<E> condition) {
        having = having.and(condition);
        return this;
    }

    /** Leaves out rows that repeat another's values. */
    public Projection<E, P> distinct() {
        distinct = true;
        return this;
    }

    /** Orders by these properties or aggregates, after any from earlier calls. */
    @SafeVarargs
    public final Projection<E, P> orderBy(Ordering<E>... orderings) {
        for (Ordering<E> ordering : orderings) {
            orders.add(ordering);
        }
        return this;
    }

    /** Orders by property names, such as a {@code ?sort=} parameter; an unknown name is a 400. */
    public Projection<E, P> orderBy(Sort sort) {
        for (Sort.Order order : sort.orders()) {
            orders.add(new Ordering<>(select.model().property(order.property()), !order.ascending()));
        }
        return this;
    }

    /** At most {@code rows} rows. */
    public Projection<E, P> limit(int rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("limit can't be negative: " + rows + ".");
        }
        limit = rows;
        return this;
    }

    /** Skips {@code rows} rows. */
    public Projection<E, P> offset(long rows) {
        if (rows < 0) {
            throw new IllegalArgumentException("offset can't be negative: " + rows + ".");
        }
        offset = rows;
        return this;
    }

    public List<P> list() {
        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(query(params, true));
        if (limit != null) {
            sql.append(" limit ?");
            params.add(limit);
        }
        if (offset > 0) {
            sql.append(" offset ?");
            params.add(offset);
        }
        return select.db().query(sql.toString(), shape.mapper(), params.toArray());
    }

    /** The first row in order. */
    public Optional<P> first() {
        limit = 1;
        return list().stream().findFirst();
    }

    /** How many rows {@link #list} would return without a limit: rows, groups or distinct values. */
    public long count() {
        List<Object> params = new ArrayList<>();
        String sql = "select count(*) from (" + query(params, false) + ") counted";
        return select.db().queryOne(sql, row -> row.getLong(1), params.toArray()).orElseThrow();
    }

    /** One page by number, with the total; the request's sort follows any {@link #orderBy}. */
    public Page<P> page(PageRequest request) {
        orderBy(request.sort());
        limit = request.size();
        offset = request.offset();
        List<P> items = list();
        return new Page<>(items, request.page(), request.size(), count());
    }

    // ------------------------------------------------------------------ SQL

    /** The select, without limit and offset; ordered when {@code ordered}. */
    private String query(List<Object> params, boolean ordered) {
        List<String> selected = selected();
        boolean grouped = !groups.isEmpty() || (columns != null && columns.stream().anyMatch(Expression::aggregate));
        List<String> grouping = groups.stream().map(select::render).toList();
        if (grouped) {
            for (int i = 0; i < selected.size(); i++) {
                if (!(columns != null && columns.get(i).aggregate()) && !grouping.contains(selected.get(i))) {
                    throw new IllegalStateException(shape.name() + "." + shape.components().get(i) + " isn't grouped or"
                        + " aggregated. Add its column to groupBy(...), or aggregate it, such as with max().");
                }
            }
        }
        StringBuilder sql = new StringBuilder(distinct ? "select distinct " : "select ");
        for (int i = 0; i < selected.size(); i++) {
            String label = shape.labels().get(i);
            sql.append(i == 0 ? "" : ", ").append(selected.get(i));
            if (!selected.get(i).equals(label)) {
                sql.append(" as ").append(label);
            }
        }
        sql.append(select.from(read(), params));
        if (!grouping.isEmpty()) {
            sql.append(" group by ").append(String.join(", ", grouping));
        }
        if (!having.isAlways()) {
            sql.append(" having ").append(select.condition(having, params));
        }
        if (ordered) {
            sql.append(orderSql(selected, grouped, grouping));
        }
        return sql.toString();
    }

    /** Each component's SQL: from {@link #columns}, or the entity's column of its name. */
    private List<String> selected() {
        if (columns != null) {
            return columns.stream().map(select::render).toList();
        }
        if (shape.columns() == null) {
            throw new IllegalStateException(shape.unmatched());
        }
        return shape.columns().stream().map(select::root).toList();
    }

    /** The relations whose columns this select reads, so their joins aren't only filters. */
    private Set<Relation<?, ?>> read() {
        List<Expression<E, ?>> read = new ArrayList<>(groups);
        if (columns != null) {
            read.addAll(columns);
        }
        for (Ordering<E> o : orders) {
            read.add(o.expression());
        }
        Set<Relation<?, ?>> out = new LinkedHashSet<>(Select.relations(read));
        out.addAll(having.relations());
        return out;
    }

    /**
     * The order: {@link #orderBy}, then what makes it total. A grouped select orders by its
     * groups, a distinct one by its columns, and any other by the id.
     */
    private String orderSql(List<String> selected, boolean grouped, List<String> grouping) {
        List<String> keys = new ArrayList<>();
        for (Ordering<E> o : orders) {
            String sql = select.render(o.expression());
            if (grouped && !o.expression().aggregate() && !grouping.contains(sql)) {
                throw new IllegalStateException("Can't order by " + o.expression() + ": it isn't grouped. Order by a"
                    + " groupBy(...) column or an aggregate.");
            }
            if (distinct && !selected.contains(sql)) {
                throw new IllegalStateException("Can't order by " + o.expression() + ": a distinct select orders by its"
                    + " columns. Order by one of " + shape.name() + "'s, or remove distinct().");
            }
            keys.add(sql + (o.descending() ? " desc" : ""));
        }
        boolean descending = !orders.isEmpty() && orders.getLast().descending();
        List<String> ties = grouped ? grouping : distinct ? selected
            : List.of(select.root(select.model().id().column()));
        for (String tie : ties) {
            if (keys.stream().noneMatch(k -> k.equals(tie) || k.equals(tie + " desc"))) {
                keys.add(tie + (descending ? " desc" : ""));
            }
        }
        return keys.isEmpty() ? "" : " order by " + String.join(", ", keys);
    }
}
