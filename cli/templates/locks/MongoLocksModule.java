package {{basePkg}}.locks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.locks.MongoLocks;
import dev.blackmarlin.mongo.Mongo;
import {{basePkg}}.mongo.MongoModule;

/**
 * Locks across the app's instances, in the MongoDB collection marlin_locks. Import this module
 * where a service needs once-only work: locks.tryRun("rebuild-index", Duration.ofMinutes(5), ...)
 * runs it if no other instance is, and try (Lock lock = locks.acquire(name, lease, wait)) holds a
 * lock with a fencing token, lock.token(). Added by `marlin add locks`.
 */
@Module(imports = MongoModule.class, exports = Locks.class)
public final class LocksModule {

    @Provides
    static Locks locks(Mongo mongo) {
        return Locks.of(new MongoLocks(mongo));
    }
}
