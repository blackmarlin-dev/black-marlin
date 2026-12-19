package dev.blackmarlin.kafka.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;

@Module(providers = {TestScope.class, Billing.class})
public final class AppModule {

    @Provides
    static Events events(Config config) {
        return Kafka.builder().fromConfig(config).build();
    }
}
