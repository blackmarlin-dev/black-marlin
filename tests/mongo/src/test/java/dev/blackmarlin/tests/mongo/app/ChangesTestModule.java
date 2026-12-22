package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.mongo.Mongo;

/** The change stream tests' app: listeners and MongoDB, nothing else. */
@Module(providers = OrderChanges.class)
public final class ChangesTestModule {
    @Provides
    static Mongo mongo(Config config) {
        return Mongo.builder().fromConfig(config).build();
    }
}
