package dev.blackmarlin.data;

/**
 * A {@link CrudRepository} for an entity with a {@link DeletedAt} component: {@code deleteById}
 * marks rows deleted, and these bring them back or remove them for good.
 *
 * @param <T>  the entity, a {@link Table} record with a {@link DeletedAt} component
 * @param <ID> the type of its {@link Id}
 */
public interface SoftDeleteRepository<T, ID> extends CrudRepository<T, ID> {

    /** Makes a deleted row live again; false when there's no deleted row with this id. */
    boolean restoreById(ID id);

    /** Removes the row from the table, deleted or not; false when there was none. */
    boolean purgeById(ID id);
}
