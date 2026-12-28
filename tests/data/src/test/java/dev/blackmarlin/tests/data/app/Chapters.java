package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.UUID;

/** Chapters, for subqueries and exists(...) on books (ADR 0085). */
@Repository
public interface Chapters extends CrudRepository<Chapter, UUID> {
}
