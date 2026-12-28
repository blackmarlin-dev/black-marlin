package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.mongo.MongoTenants;

@Module(providers = {Orders.class, Customers.class, M2Orders.class, Notes.class, Patients.class, Wallets.class})
public final class MongoTestModule {
    @Provides
    static Mongo mongo(Config config) {
        return Mongo.builder().fromConfig(config).build();
    }

    @Provides
    static MongoTenants mongoTenants() {
        return MongoTenants.fromClaim("tenant");
    }
}
