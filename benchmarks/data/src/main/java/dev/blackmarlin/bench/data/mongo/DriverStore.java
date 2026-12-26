package dev.blackmarlin.bench.data.mongo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.result.UpdateResult;
import dev.blackmarlin.bench.data.Status;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

/**
 * The MongoDB Java driver by hand, as its documentation writes it: org.bson.Document in and out,
 * mapped to the same record, with the same fields and an optimistic version check.
 */
public final class DriverStore implements MongoStore {

    /** The same shape as the marlin document, so both stacks build what an app would use. */
    record Order(ObjectId id, String customerEmail, Status status, BigDecimal total, long version, Instant createdAt,
                 Instant updatedAt) {
    }

    private final MongoClient client = MongoClients.create(MongoData.URL);
    private final MongoCollection<Document> orders = client.getDatabase(MongoData.DATABASE).getCollection("bench_orders");

    @Override
    public Object findById(ObjectId id) {
        return map(orders.find(Filters.eq("_id", id)).first());
    }

    @Override
    public Object newestPaid() {
        List<Order> out = new ArrayList<>(50);
        orders.find(Filters.eq("status", "PAID")).sort(Sorts.descending("createdAt")).limit(50).forEach(d -> out.add(map(d)));
        return out;
    }

    @Override
    public Object insertOne() {
        Document doc = draft(0, Instant.now());
        orders.insertOne(doc);
        return map(doc);
    }

    @Override
    public Object insertBatch(int count) {
        Instant now = Instant.now();
        List<Document> docs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            docs.add(draft(i, now));
        }
        orders.insertMany(docs);
        List<Order> out = new ArrayList<>(count);
        docs.forEach(d -> out.add(map(d)));
        return out;
    }

    @Override
    public Object updateTotal(ObjectId id) {
        Order order = map(orders.find(Filters.eq("_id", id)).first());
        Instant now = Instant.now();
        BigDecimal total = order.total().add(BigDecimal.ONE);
        UpdateResult result = orders.updateOne(Filters.and(Filters.eq("_id", id), Filters.eq("version", order.version())),
            new Document("$set", new Document("total", new Decimal128(total)).append("updatedAt", Date.from(now))
                .append("version", order.version() + 1)));
        if (result.getModifiedCount() != 1) {
            throw new IllegalStateException("Order " + id + " changed meanwhile.");
        }
        return new Order(id, order.customerEmail(), order.status(), total, order.version() + 1, order.createdAt(), now);
    }

    private static Document draft(int i, Instant now) {
        Date at = Date.from(now);
        return new Document("_id", new ObjectId()).append("customerEmail", "draft" + i + "@example.com")
            .append("status", "DRAFT").append("total", new Decimal128(new BigDecimal("9.99"))).append("version", 0L)
            .append("createdAt", at).append("updatedAt", at);
    }

    private static Order map(Document d) {
        return new Order(d.getObjectId("_id"), d.getString("customerEmail"), Status.valueOf(d.getString("status")),
            d.get("total", Decimal128.class).bigDecimalValue(), d.getLong("version"), d.getDate("createdAt").toInstant(),
            d.getDate("updatedAt").toInstant());
    }

    @Override
    public void close() {
        client.close();
    }
}
