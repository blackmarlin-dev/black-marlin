package {{basePkg}}.queue;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.queue.Queues;

/**
 * The app's queues, with jobs kept in memory: they're lost when the app stops, and each instance
 * has its own. To keep them in Redis or Postgres, pass a RedisQueueStore or DatabaseQueueStore to
 * store(...). Import this module where services add jobs with {@code queues.of(...)}; @Worker
 * methods run them. Settings per queue are under marlin.queues.<name>. Added by
 * `marlin add queue`.
 */
@Module(exports = Queues.class)
public final class QueueModule {

    @Provides
    static Queues queues(Config config) {
        return Queues.builder().fromConfig(config).build();
    }
}
