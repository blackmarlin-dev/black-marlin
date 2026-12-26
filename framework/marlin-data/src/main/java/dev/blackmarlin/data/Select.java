package dev.blackmarlin.data;

import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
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
 * }</pre>
 *
 * <p>Results are always ordered, with the id last, so pages never overlap. A tenant-scoped entity
 * is filtered by the current tenant, and one with {@link DeletedAt} skips deleted rows unless
 * {@link #withDeleted} is called, as in every generated query. A {@code Select} is a builder:
 * build it, run it once, and don't share it between threads.
 */
public final class Select<E> {

    private final Db db;
    private final TableModel<E> model;
    private final Supplier<Object> tenant;
    private Condition<E> where = Condition.always();
    private final List<Ordering<E>> orders = new ArrayList<>();
    private Integer limit;
    private long offset;
    private boolean withDeleted;

    /**
     * Called by generated repositories.
     *
     * @param tenant the current tenant's id as the column holds it, or {@code null} for none; the
     *               supplier itself is {@code null} when the entity has no {@code @TenantId}
     */
    public Select(Db db, TableModel<E> model, Supplier<Object> tenant) {
        this.db = db;
        this.model = model;
        this.tenant = tenant;
    }

    /** Adds a condition; several calls must all hold. */
    public Select<E> where(Condition<E> condition) {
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

    public List<E> list() {
        Object t = currentTenant();
        List<Object> params = new ArrayList<>();
        String sql = "select " + model.columns() + " from " + model.table() + whereSql(where, t, params) + orderSql(keys());
        if (limit != null) {
            sql += " limit ?";
            params.add(limit);
        }
        if (offset > 0) {
            sql += " offset ?";
            params.add(offset);
        }
        return db.query(sql, model.mapper(), params.toArray());
    }

    /** The first row in order. */
    public Optional<E> first() {
        limit = 1;
        return list().stream().findFirst();
    }

    public long count() {
        List<Object> params = new ArrayList<>();
        String sql = "select count(*) from " + model.table() + whereSql(where, currentTenant(), params);
        return db.queryOne(sql, row -> row.getLong(1), params.toArray()).orElseThrow();
    }

    public boolean exists() {
        List<Object> params = new ArrayList<>();
        String sql = "select exists(select 1 from " + model.table() + whereSql(where, currentTenant(), params) + ")";
        return db.queryOne(sql, row -> row.getBoolean(1), params.toArray()).orElseThrow();
    }

    /** One page by number, with the total; the request's sort follows any {@link #orderBy}. */
    public Page<E> page(PageRequest request) {
        orderBy(request.sort());
        limit = request.size();
        offset = request.offset();
        List<E> items = list();
        return new Page<>(items, request.page(), request.size(), count());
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
        Condition<E> condition = cursor == null ? where : where.and(after(keys, decode(keys, cursor)));
        Object t = currentTenant();
        List<Object> params = new ArrayList<>();
        String sql = "select " + model.columns() + " from " + model.table() + whereSql(condition, t, params) + orderSql(keys)
            + " limit ?";
        params.add(size + 1);
        List<E> rows = db.query(sql, model.mapper(), params.toArray());
        if (rows.size() <= size) {
            return new Slice<>(rows, null);
        }
        return new Slice<>(rows.subList(0, size), encode(keys, rows.get(size - 1)));
    }

    /**
     * Deletes the matching rows and returns how many. Needs a {@link #where}: to empty a table,
     * write the SQL yourself. With {@link DeletedAt}, marks live rows deleted instead.
     */
    public long delete() {
        if (where.isAlways()) {
            throw new IllegalStateException("delete() without where(...) would delete every " + model.entity()
                + ". Add a condition; to empty the table, write the SQL with Db.");
        }
        List<Object> params = new ArrayList<>();
        if (model.deletedColumn() != null) {
            withDeleted = false;
            return db.update("update " + model.table() + " set " + model.deletedColumn() + " = now()"
                + whereSql(where, currentTenant(), params), params.toArray());
        }
        return db.update("delete from " + model.table() + whereSql(where, currentTenant(), params), params.toArray());
    }

    // ------------------------------------------------------------------ SQL

    private Object currentTenant() {
        return tenant == null ? null : tenant.get();
    }

    private String whereSql(Condition<E> condition, Object tenantValue, List<Object> params) {
        boolean live = model.deletedColumn() != null && !withDeleted;
        if (!condition.isAlways()) {
            params.addAll(condition.params());
        }
        if (tenantValue == null && !live) {
            return condition.isAlways() ? "" : " where " + condition.sql();
        }
        StringBuilder out = new StringBuilder(" where ");
        if (!condition.isAlways()) {
            out.append('(').append(condition.sql()).append(") and ");
        }
        if (tenantValue != null) {
            out.append(model.tenantColumn()).append(" = ? and ");
            params.add(tenantValue);
        }
        if (live) {
            out.append(model.deletedColumn()).append(" is null and ");
        }
        out.setLength(out.length() - " and ".length());
        return out.toString();
    }

    /** The order, ending with the id so it's total; the id follows the last column's direction. */
    private List<Ordering<E>> keys() {
        String id = model.id().column();
        for (Ordering<E> o : orders) {
            if (o.property().column().equals(id)) {
                return orders;
            }
        }
        List<Ordering<E>> keys = new ArrayList<>(orders.size() + 1);
        keys.addAll(orders);
        keys.add(new Ordering<>(model.id(), !orders.isEmpty() && orders.getLast().descending()));
        return keys;
    }

    private static <E> String orderSql(List<Ordering<E>> keys) {
        StringBuilder out = new StringBuilder(" order by ");
        for (int i = 0; i < keys.size(); i++) {
            Ordering<E> k = keys.get(i);
            out.append(i == 0 ? "" : ", ").append(k.property().column()).append(k.descending() ? " desc" : "");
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
            StringBuilder sql = new StringBuilder("(");
            for (int i = 0; i < keys.size(); i++) {
                sql.append(i == 0 ? "" : ", ").append(keys.get(i).property().column());
            }
            sql.append(descending ? ") < (" : ") > (");
            for (int i = 0; i < keys.size(); i++) {
                sql.append(i == 0 ? "?" : ", ?");
            }
            return new Condition<>(sql.append(')').toString(), values);
        }
        List<String> alternatives = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            List<String> parts = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                parts.add(keys.get(j).property().column() + " = ?");
                params.add(values.get(j));
            }
            parts.add(keys.get(i).property().column() + (keys.get(i).descending() ? " < ?" : " > ?"));
            params.add(values.get(i));
            alternatives.add("(" + String.join(" and ", parts) + ")");
        }
        return new Condition<>("(" + String.join(" or ", alternatives) + ")", params);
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
