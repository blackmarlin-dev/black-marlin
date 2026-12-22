package dev.blackmarlin.tests.mongo.app;

import com.mongodb.client.MongoDatabase;
import dev.blackmarlin.mongo.Migration;
import dev.blackmarlin.mongo.MongoMigration;
import org.bson.Document;

@Migration(version = 1, description = "create migration probe")
public final class V1CreateMigrationProbe implements MongoMigration {
    @Override
    public void migrate(MongoDatabase database) {
        database.getCollection("migration_probe").insertOne(new Document("_id", "created")
            .append("value", "ready"));
    }
}
