package {{basePkg}}.scheduler;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.redis.Redis;
import dev.blackmarlin.scheduler.RedisJobLock;
{{redisModuleImport}}

/**
 * Makes each scheduled run of a @Cron or @Every job happen on one instance only: the first instance
 * to claim the run in Redis runs it, the others skip it. Without a lock every instance runs every
 * job. Added by `marlin add scheduler`.
 */
@Module(imports = {{redisModule}}.class)
public final class SchedulerModule {

    @Provides
    static RedisJobLock jobLock(Redis redis) {
        return new RedisJobLock(redis);
    }
}
