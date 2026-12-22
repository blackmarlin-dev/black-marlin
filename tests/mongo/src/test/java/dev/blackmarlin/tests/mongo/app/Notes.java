package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.CrudRepository;
import dev.blackmarlin.mongo.Repository;
import org.bson.types.ObjectId;

@Repository
public interface Notes extends CrudRepository<Note, ObjectId> {
}
