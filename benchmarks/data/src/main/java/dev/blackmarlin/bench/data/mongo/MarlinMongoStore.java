package dev.blackmarlin.bench.data.mongo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.mongo.Mongo;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.bson.types.ObjectId;

/** marlin-mongo: the generated repository and codec, created as the wiring would. */
public final class MarlinMongoStore implements MongoStore {

    private final MongoClient client = MongoClients.create(MongoData.URL);
    private final MarlinDocs orders = new MarlinDocs_Impl(Mongo.of(client, MongoData.DATABASE));

    @Override
    public Object findById(ObjectId id) {
        return orders.findById(id).orElseThrow();
    }

    @Override
    public Object newestPaid() {
        return orders.select().where(MarlinDoc_.status.eq(Status.PAID)).orderBy(MarlinDoc_.createdAt.desc()).limit(50).list();
    }

    @Override
    public Object insertOne() {
        return orders.insert(draft(0));
    }

    @Override
    public Object insertBatch(int count) {
        List<MarlinDoc> batch = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            batch.add(draft(i));
        }
        return orders.insertAll(batch);
    }

    @Override
    public Object updateTotal(ObjectId id) {
        MarlinDoc order = orders.getById(id);
        return orders.update(order.withTotal(order.total().add(BigDecimal.ONE)));
    }

    private static MarlinDoc draft(int i) {
        return new MarlinDoc(null, "draft" + i + "@example.com", Status.DRAFT, new BigDecimal("9.99"), 0, null, null);
    }

    @Override
    public void close() {
        client.close();
    }
}
