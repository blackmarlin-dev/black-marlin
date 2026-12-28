package dev.blackmarlin.bench.frameworks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.client.Http;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;

@Module(controllers = {BenchController.class, DataController.class, QueryController.class, ClientController.class}, providers = {Worlds.class, PurchaseOrders.class, Customers.class, UpstreamClient.class})
public final class BenchModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    /** The clients suite's client: VARIANT=http for Http by hand, otherwise the @HttpClient interface. */
    @Provides
    static Upstream upstream(Config config, UpstreamClient declared) {
        return "http".equals(System.getenv("VARIANT"))
            ? new Upstream.ByHand(Http.fromConfig(config, "upstream"))
            : new Upstream.Declared(declared);
    }

    /** The queries suite's builder: VARIANT=typeorm for ADR 0086's, otherwise ADR 0085's typed one. */
    @Provides
    static OrderQueries orderQueries(PurchaseOrders orders) {
        return "typeorm".equals(System.getenv("VARIANT")) ? new TypeOrmQueries(orders) : new TypedQueries(orders);
    }
}
