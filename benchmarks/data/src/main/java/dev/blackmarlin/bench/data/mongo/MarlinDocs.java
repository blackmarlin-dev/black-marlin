package dev.blackmarlin.bench.data.mongo;

import dev.blackmarlin.mongo.CrudRepository;
import dev.blackmarlin.mongo.Repository;
import org.bson.types.ObjectId;

@Repository
public interface MarlinDocs extends CrudRepository<MarlinDoc, ObjectId> {
}
