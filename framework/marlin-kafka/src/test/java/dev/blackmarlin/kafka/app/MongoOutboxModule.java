package dev.blackmarlin.kafka.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.MongoOutbox;
import dev.blackmarlin.mongo.Mongo;

/** The test app with MongoDB and an outbox in it, as marlin add kafka writes it on MongoDB. */
@Module(providers = {TestScope.class, Billing.class})
public final class MongoOutboxModule {

    @Provides
    static Mongo mongo(Config config) {
        return Mongo.builder().fromConfig(config).build();
    }

    @Provides
    static MongoOutbox outbox(Mongo mongo) {
        return new MongoOutbox(mongo);
    }

    @Provides
    static Events events(Config config, MongoOutbox outbox) {
        return Kafka.builder().fromConfig(config).outbox(outbox).build();
    }
}
