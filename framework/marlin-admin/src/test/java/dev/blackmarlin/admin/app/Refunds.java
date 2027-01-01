package dev.blackmarlin.admin.app;

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;

@Repository
public interface Refunds extends CrudRepository<Refund, Long> {
}
