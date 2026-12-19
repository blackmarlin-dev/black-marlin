package {{basePkg}}.kafka;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.kafka.DatabaseOutbox;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
{{dbModuleImport}}

/**
 * Kafka, at marlin.kafka.bootstrap-servers, with an outbox in Postgres (table marlin_outbox): an
 * event published inside a transaction is sent once it commits, and never if it rolls back.
 * Import this module to inject Events and publish with events.publish(new OrderPlaced(...));
 * @Consumer methods on providers consume. Inject DatabaseOutbox to see, retry or remove events
 * Kafka wouldn't take. Tests start Kafka in Docker, or use TestEvents instead. Added by
 * `marlin add kafka`.
 */
@Module(imports = {{dbModule}}.class, exports = {Events.class, DatabaseOutbox.class})
public final class KafkaModule {

    @Provides
    static DatabaseOutbox outbox(Db db) {
        return new DatabaseOutbox(db);
    }

    @Provides
    static Events events(Config config, DatabaseOutbox outbox) {
        return Kafka.builder().fromConfig(config).outbox(outbox).build();
    }
}
