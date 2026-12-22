package {{basePkg}}.kafka;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;
import dev.blackmarlin.kafka.MongoOutbox;
import dev.blackmarlin.mongo.Mongo;
import {{basePkg}}.mongo.MongoModule;

/**
 * Kafka, at marlin.kafka.bootstrap-servers, with an outbox in MongoDB (collection marlin_outbox):
 * an event published inside a @Transactional method is sent once it commits, and never if it rolls
 * back. Import this module to inject Events and publish with events.publish(new OrderPlaced(...));
 * @Consumer methods on providers consume. Inject MongoOutbox to see, retry or remove events Kafka
 * wouldn't take. Tests start Kafka in Docker, or use TestEvents instead. Added by
 * `marlin add kafka`.
 */
@Module(imports = MongoModule.class, exports = {Events.class, MongoOutbox.class})
public final class KafkaModule {

    @Provides
    static MongoOutbox outbox(Mongo mongo) {
        return new MongoOutbox(mongo);
    }

    @Provides
    static Events events(Config config, MongoOutbox outbox) {
        return Kafka.builder().fromConfig(config).outbox(outbox).build();
    }
}
