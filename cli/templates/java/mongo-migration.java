package {{pkg}};

import com.mongodb.client.MongoDatabase;
import dev.blackmarlin.mongo.Migration;
import dev.blackmarlin.mongo.MongoMigration;

@Migration(version = {{version}}, description = {{description}})
public final class V{{version}}{{Name}} implements MongoMigration {
    @Override
    public void migrate(MongoDatabase database) {
        // Apply a collection, index, validator or document change here.
    }
}
