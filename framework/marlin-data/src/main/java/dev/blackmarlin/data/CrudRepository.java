package dev.blackmarlin.data;

import java.util.List;
import java.util.Optional;

/**
 * The operations every {@link Repository} has. Writes are explicit: {@link #insert} adds a row,
 * {@link #update} changes one that exists, and {@link #upsert} does either when you mean that.
 * Nothing is tracked or flushed later, and saving a record never writes other tables.
 *
 * @param <T>  the entity, a {@link Table} record
 * @param <ID> the type of its {@link Id}
 */
public interface CrudRepository<T, ID> {

    Optional<T> findById(ID id);

    /** The row, or 404 naming the entity and id. */
    T getById(ID id);

    List<T> findAllById(List<ID> ids);

    /** Every row, ordered by id. Use {@link #findAll(PageRequest)} on large tables. */
    List<T> findAll();

    List<T> findAll(Sort sort);

    Page<T> findAll(PageRequest page);

    long count();

    boolean existsById(ID id);

    /**
     * Adds the row and returns it as stored, with generated ids, {@link CreatedAt} times and
     * defaults filled in. 409 when the id or another unique value is taken.
     */
    T insert(T entity);

    /** Adds the rows with as few statements as possible and returns them as stored, in order. */
    List<T> insertAll(List<T> entities);

    /**
     * Changes every column of the row with this id, except the id, the tenant and
     * {@link CreatedAt}, and returns it as stored. 404 when there's no such row; with a
     * {@link Version}, 409 when someone else changed it since it was read.
     */
    T update(T entity);

    /** Inserts the row, or updates it when its id exists. No version check. */
    T upsert(T entity);

    /**
     * Deletes the row; false when there was none. With a {@link DeletedAt} component, marks it
     * deleted instead, and false when it already was.
     */
    boolean deleteById(ID id);

    /**
     * A typed query, with conditions from the entity's generated properties:
     * {@code select().where(Order_.status.eq(PAID)).orderBy(Order_.createdAt.desc()).slice(20, cursor)}.
     */
    Select<T> select();

    /**
     * Some columns, or totals, into a record declared in this repository:
     * {@code select(OrderTotal.class).where(Order_.status.eq(PAID)).list()}. Its components read
     * the entity's columns of the same names, or the values {@link Projection#columns} gives.
     */
    <P extends Record> Projection<T, P> select(Class<P> type);

    /**
     * One column of the matching rows, for {@link Property#in(Subquery)}:
     * {@code Order_.customerId.in(customers.select(Customer_.id).where(Customer_.country.eq("NG")))}.
     */
    default <V> Subquery<T, V> select(Property<T, V> column) {
        return new Subquery<>(select(), column);
    }

    /**
     * A query builder with TypeORM's syntax, for teams that know it; {@code alias} names this
     * entity in its strings:
     * {@code createQueryBuilder("order").where("order.status = :status", Map.of("status", PAID)).getMany()}.
     * The strings are read into the same query as {@link #select()}'s.
     */
    default QueryBuilder<T> createQueryBuilder(String alias) {
        return new QueryBuilder<>(this, alias);
    }

    /**
     * Changes columns of the rows a condition picks, in one statement:
     * {@code update().set(Order_.status, SHIPPED).where(Order_.status.eq(PAID)).execute()}.
     */
    Update<T> update();
}
