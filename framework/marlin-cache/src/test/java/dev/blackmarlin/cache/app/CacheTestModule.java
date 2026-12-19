package dev.blackmarlin.cache.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Tenants;

/** A cached service, a database for transactions, and tenants. */
@Module(providers = Catalogue.class)
public final class CacheTestModule {

    @Provides
    static Db db() {
        return Db.builder().url("jdbc:h2:mem:cache-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
    }

    @Provides
    static Tenants tenants() {
        return Tenants.fromClaim("tenant");
    }
}
