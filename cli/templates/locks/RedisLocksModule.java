package {{basePkg}}.locks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.locks.RedisLocks;
import dev.blackmarlin.redis.Redis;
{{redisModuleImport}}

/**
 * Locks across the app's instances, in Redis. Import this module where a service needs once-only
 * work: locks.tryRun("rebuild-index", Duration.ofMinutes(5), ...) runs it if no other instance is,
 * and try (Lock lock = locks.acquire(name, lease, wait)) holds a lock with a fencing token,
 * lock.token(). Keep Redis persistent (AOF) when tokens guard writes. Added by `marlin add locks`.
 */
@Module(imports = {{redisModule}}.class, exports = Locks.class)
public final class LocksModule {

    @Provides
    static Locks locks(Redis redis) {
        return Locks.of(new RedisLocks(redis));
    }
}
