package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;

@Module(controllers = {BenchController.class, DataController.class, QueryController.class}, providers = {Worlds.class, PurchaseOrders.class, Customers.class})
public final class BenchModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    /** The queries suite's builder: VARIANT=typeorm for ADR 0086's, otherwise ADR 0085's typed one. */
    @Provides
    static OrderQueries orderQueries(PurchaseOrders orders) {
        return "typeorm".equals(System.getenv("VARIANT")) ? new TypeOrmQueries(orders) : new TypedQueries(orders);
    }
}
