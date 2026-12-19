package {{basePkg}}.kafka;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.kafka.Events;
import dev.blackmarlin.kafka.Kafka;

/**
 * Kafka, at marlin.kafka.bootstrap-servers. Import this module to inject Events and publish with
 * events.publish(new OrderPlaced(...)); @Consumer methods on providers consume. Tests start Kafka
 * in Docker, or use TestEvents instead. Added by `marlin add kafka`.
 */
@Module(exports = Events.class)
public final class KafkaModule {

    @Provides
    static Events events(Config config) {
        return Kafka.builder().fromConfig(config).build();
    }
}
