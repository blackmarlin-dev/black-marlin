package {{basePkg}}.queue;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.queue.RedisQueueStore;
import dev.blackmarlin.redis.Redis;
{{redisModuleImport}}

/**
 * The app's queues, with jobs kept in Redis so every instance shares them and they outlive
 * restarts. Import this module where services add jobs with {@code queues.of(...)}; @Worker
 * methods run them. Settings per queue are under marlin.queues.<name>. Added by
 * `marlin add queue`.
 */
@Module(imports = {{redisModule}}.class, exports = Queues.class)
public final class QueueModule {

    @Provides
    static Queues queues(Config config, Redis redis) {
        return Queues.builder().fromConfig(config).store(new RedisQueueStore(redis)).build();
    }
}
