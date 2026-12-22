package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.CreatedAt;
import dev.blackmarlin.mongo.CreatedBy;
import dev.blackmarlin.mongo.DeletedAt;
import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Id;
import dev.blackmarlin.mongo.Ref;
import dev.blackmarlin.mongo.TenantId;
import dev.blackmarlin.mongo.UpdatedAt;
import dev.blackmarlin.mongo.UpdatedBy;
import dev.blackmarlin.mongo.Version;
import java.time.Instant;
import org.bson.types.ObjectId;

@Document("m2_orders")
public record M2Order(
    @Id ObjectId id,
    String status,
    @Ref(Customer.class) Customer customer,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt,
    @CreatedBy String createdBy,
    @UpdatedBy String updatedBy,
    @DeletedAt Instant deletedAt,
    @TenantId String tenantId,
    @Version long version) {
}
