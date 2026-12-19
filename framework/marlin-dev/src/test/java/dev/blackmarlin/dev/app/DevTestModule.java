package dev.blackmarlin.dev.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.data.Db;

/** Orders that log, read a cache and query a database, so each Dev UI section has something to show. */
@Module(controllers = OrdersController.class, providers = Prices.class)
public final class DevTestModule {

    @Provides
    static Db db() {
        return Db.builder().url("jdbc:h2:mem:dev-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
    }
}
