package dev.blackmarlin.kafka.chain;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.app.TestScope;

@Module(providers = {TestScope.class, SkipTestOrders.class, Stamp.class, Ledger.class})
public final class ChainModule {

    @Provides
    static Events events(Config config) {
        return Kafka.builder().fromConfig(config).build();
    }
}
