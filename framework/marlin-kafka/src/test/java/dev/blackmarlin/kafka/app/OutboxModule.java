package dev.blackmarlin.kafka.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.kafka.DatabaseOutbox;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;

/** The test app with Postgres and an outbox in it, as marlin add kafka writes it on Postgres. */
@Module(providers = {TestScope.class, Billing.class})
public final class OutboxModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    @Provides
    static DatabaseOutbox outbox(Db db) {
        return new DatabaseOutbox(db);
    }

    @Provides
    static Events events(Config config, DatabaseOutbox outbox) {
        return Kafka.builder().fromConfig(config).outbox(outbox).build();
    }
}
