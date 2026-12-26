package dev.blackmarlin.bench.data.mongo;

import dev.blackmarlin.bench.data.Status;
import dev.blackmarlin.mongo.CreatedAt;
import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Id;
import dev.blackmarlin.mongo.Index;
import dev.blackmarlin.mongo.UpdatedAt;
import dev.blackmarlin.mongo.Version;
import java.math.BigDecimal;
import java.time.Instant;
import org.bson.types.ObjectId;

/** The benchmark order as a marlin-mongo document: the same fields as the Postgres row. */
@Document("bench_orders")
@Index(value = {"status", "createdAt desc"}, name = "status_created")
public record MarlinDoc(
    @Id ObjectId id,
    String customerEmail,
    Status status,
    BigDecimal total,
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {

    public MarlinDoc withTotal(BigDecimal total) {
        return new MarlinDoc(id, customerEmail, status, total, version, createdAt, updatedAt);
    }
}
