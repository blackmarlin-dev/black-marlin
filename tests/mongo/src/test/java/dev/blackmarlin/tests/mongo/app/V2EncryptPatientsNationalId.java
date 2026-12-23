package dev.blackmarlin.tests.mongo.app;

import com.mongodb.client.MongoDatabase;
import dev.blackmarlin.mongo.Migration;
import dev.blackmarlin.mongo.MongoEncryption;
import dev.blackmarlin.mongo.MongoMigration;

@Migration(version = 2, description = "encrypt patients nationalId")
public final class V2EncryptPatientsNationalId implements MongoMigration {
    @Override
    public void migrate(MongoDatabase database) {
        // Runs with the app's keys bound; without them, encryptExisting fails naming the fix.
        MongoEncryption.encryptExisting(database.getCollection("patients"), "nationalId", true);
    }
}
