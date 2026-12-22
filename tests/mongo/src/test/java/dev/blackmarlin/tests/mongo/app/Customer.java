package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.Document;
import dev.blackmarlin.mongo.Id;
import dev.blackmarlin.mongo.TenantId;
import org.bson.types.ObjectId;

@Document("customers")
public record Customer(@Id ObjectId id, String name, @TenantId String tenantId) {
}
