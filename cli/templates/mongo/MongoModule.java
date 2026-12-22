package {{basePkg}}.mongo;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.mongo.Mongo;

/** The application's MongoDB client, from mongo.url and mongo.database. */
@Module(exports = Mongo.class)
public final class MongoModule {

    @Provides
    static Mongo mongo(Config config) {
        return Mongo.builder().fromConfig(config).build();
    }
}
