package dev.blackmarlin.locks.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.locks.MemoryLocks;

@Module(providers = Feed.class, exports = Locks.class)
public final class AppModule {

    @Provides
    static Locks locks() {
        return Locks.of(new MemoryLocks());
    }
}
