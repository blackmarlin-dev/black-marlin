package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.CrudRepository;
import dev.blackmarlin.mongo.Repository;
import java.util.Optional;
import org.bson.types.ObjectId;

@Repository
public interface Customers extends CrudRepository<Customer, ObjectId> {
    Optional<Customer> findByName(String name);
}
