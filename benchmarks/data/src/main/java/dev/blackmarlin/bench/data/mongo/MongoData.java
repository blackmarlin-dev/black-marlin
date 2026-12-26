package dev.blackmarlin.bench.data.mongo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Projections;
import dev.blackmarlin.mongo.Mongo;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

/** The benchmark collection: created by marlin-mongo (schema and index), 100,000 seeded documents, sample ids. */
public final class MongoData {

    public static final String URL = env("BENCH_MONGO_URL");
    public static final String DATABASE = "bench";
    static final int DOCUMENTS = 100_000;
    private static final String[] STATUSES = {"NEW", "PAID", "SHIPPED", "CANCELLED"};

    private MongoData() {
    }

    /**
     * Creates the collection the way the marlin repository does, with its validator and index, so
     * both stacks write to the same collection; seeds it once.
     */
    public static void prepare() {
        try (MongoClient client = MongoClients.create(URL)) {
            new MarlinDocs_Impl(Mongo.of(client, DATABASE));
            MongoCollection<Document> orders = client.getDatabase(DATABASE).getCollection("bench_orders");
            if (orders.countDocuments(Filters.ne("status", "DRAFT")) > 0) {
                return;
            }
            Instant now = Instant.now();
            List<Document> batch = new ArrayList<>(1_000);
            for (int i = 1; i <= DOCUMENTS; i++) {
                batch.add(new Document("_id", new ObjectId())
                    .append("customerEmail", "customer" + i + "@example.com")
                    .append("status", STATUSES[i % 4])
                    .append("total", new Decimal128(BigDecimal.valueOf(i % 1000).add(new BigDecimal("0.99"))))
                    .append("version", 0L)
                    .append("createdAt", Date.from(now.minusSeconds(i)))
                    .append("updatedAt", Date.from(now)));
                if (batch.size() == 1_000) {
                    orders.insertMany(batch);
                    batch.clear();
                }
            }
        }
    }

    /** Ids of seeded documents, for reads and updates. */
    public static ObjectId[] sampleIds(int count) {
        try (MongoClient client = MongoClients.create(URL)) {
            List<ObjectId> ids = new ArrayList<>(count);
            client.getDatabase(DATABASE).getCollection("bench_orders").find(Filters.ne("status", "DRAFT"))
                .projection(Projections.include("_id")).sort(new Document("_id", 1)).limit(count)
                .forEach(d -> ids.add(d.getObjectId("_id")));
            return ids.toArray(ObjectId[]::new);
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " isn't set. Run benchmarks/data/run.sh --mongo, which starts MongoDB and sets it.");
        }
        return value;
    }
}
