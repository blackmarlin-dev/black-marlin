package {{basePkg}}.locks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.locks.MemoryLocks;

/**
 * Locks in this instance's memory: they don't stop another instance, so they only fit an app that
 * runs one. For several, pass a DatabaseLocks, MongoLocks or RedisLocks to Locks.of(...). Import
 * this module where a service needs once-only work. Added by `marlin add locks`.
 */
@Module(exports = Locks.class)
public final class LocksModule {

    @Provides
    static Locks locks() {
        return Locks.of(new MemoryLocks());
    }
}
