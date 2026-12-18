package {{basePkg}}.queue;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.queue.DatabaseQueueStore;
import dev.blackmarlin.queue.Queues;
{{dbModuleImport}}

/**
 * The app's queues, with jobs kept in Postgres (table marlin_queue_jobs). A job added inside a
 * transaction is queued only if it commits. Import this module where services add jobs with
 * {@code queues.of(...)}; @Worker methods run them. Settings per queue are under
 * marlin.queues.<name>. Added by `marlin add queue`.
 */
@Module(imports = {{dbModule}}.class, exports = Queues.class)
public final class QueueModule {

    @Provides
    static Queues queues(Config config, Db db) {
        return Queues.builder().fromConfig(config).store(new DatabaseQueueStore(db)).build();
    }
}
