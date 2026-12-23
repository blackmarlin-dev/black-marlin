package {{basePkg}}.locks;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.locks.DatabaseLocks;
import dev.blackmarlin.locks.Locks;
{{dbModuleImport}}

/**
 * Locks across the app's instances, in the Postgres table marlin_locks. Import this module where a
 * service needs once-only work: locks.tryRun("rebuild-index", Duration.ofMinutes(5), ...) runs it
 * if no other instance is, and try (Lock lock = locks.acquire(name, lease, wait)) holds a lock
 * with a fencing token, lock.token(). Added by `marlin add locks`.
 */
@Module(imports = {{dbModule}}.class, exports = Locks.class)
public final class LocksModule {

    @Provides
    static Locks locks(Db db) {
        return Locks.of(new DatabaseLocks(db));
    }
}
