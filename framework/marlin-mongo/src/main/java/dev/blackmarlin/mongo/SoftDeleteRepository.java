package dev.blackmarlin.mongo;

/** Repository operations for a document with a {@link DeletedAt} component. */
public interface SoftDeleteRepository<T, ID> extends CrudRepository<T, ID> {
    /** Restore a deleted document. Returns false when no deleted document with this id exists. */
    boolean restoreById(ID id);

    /** Physically remove a document, whether live or soft-deleted. */
    boolean purgeById(ID id);
}
