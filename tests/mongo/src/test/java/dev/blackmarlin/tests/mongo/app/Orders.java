package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.CrudRepository;
import dev.blackmarlin.mongo.Page;
import dev.blackmarlin.mongo.PageRequest;
import dev.blackmarlin.mongo.Repository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.bson.types.ObjectId;

@Repository
public interface Orders extends CrudRepository<Order, ObjectId> {
    Optional<Order> findByEmail(String email);

    List<Order> findByStatusAndCreatedAtAfter(Order.State status, Instant createdAt);

    Page<Order> findByStatus(Order.State status, PageRequest page);
}
