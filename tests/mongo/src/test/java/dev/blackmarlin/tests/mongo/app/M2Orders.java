package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.Aggregate;
import dev.blackmarlin.mongo.Query;
import dev.blackmarlin.mongo.Repository;
import dev.blackmarlin.mongo.SoftDeleteRepository;
import java.util.List;
import org.bson.Document;
import org.bson.types.ObjectId;

@Repository
public interface M2Orders extends SoftDeleteRepository<M2Order, ObjectId> {
    @Query("{ status: ?0 }")
    List<M2Order> findByQueryStatus(String status);

    @Aggregate({"{$group: {_id: \"$status\", total: {$sum: 1}}}"})
    List<Document> totalsByStatus();
}
