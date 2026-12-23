package {{pkg}};

import com.mongodb.client.MongoDatabase;
import dev.blackmarlin.mongo.Migration;
import dev.blackmarlin.mongo.MongoEncryption;
import dev.blackmarlin.mongo.MongoMigration;

@Migration(version = {{version}}, description = {{description}})
public final class V{{version}}{{Name}} implements MongoMigration {
    @Override
    public void migrate(MongoDatabase database) {
        // Encrypts the plain values of {{collection}}.{{field}} ({{record}}.{{component}}) in batches of 500, with the
        // keys in marlin.encryption{{searchableNote}}. Values that already decrypt are skipped, so it's safe to run again.
        MongoEncryption.encryptExisting(database.getCollection({{collectionLiteral}}), {{fieldLiteral}}, {{searchable}});
    }
}
