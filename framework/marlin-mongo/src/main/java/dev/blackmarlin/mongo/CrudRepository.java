package dev.blackmarlin.mongo;

import java.util.List;
import java.util.Optional;

/** Explicit document operations. Writes do not cascade to other collections. */
public interface CrudRepository<T, ID> {
    Optional<T> findById(ID id);
    T getById(ID id);
    List<T> findAllById(List<ID> ids);
    List<T> findAll();
    Page<T> findAll(PageRequest page);
    long count();
    boolean existsById(ID id);
    /** Start a typed MongoDB filter and sort query using the generated {@code <Document>_} metamodel. */
    MongoSelect<T, ID> select();
    T insert(T document);
    List<T> insertAll(List<T> documents);
    /** Replaces an existing document, or answers 404 if it does not exist. */
    T update(T document);
    boolean deleteById(ID id);
}
