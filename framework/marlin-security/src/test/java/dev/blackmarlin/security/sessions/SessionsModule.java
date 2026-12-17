package dev.blackmarlin.security.sessions;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.security.InMemorySessionStore;
import dev.blackmarlin.security.Sessions;
import java.time.Duration;

@Module(controllers = SessionsController.class)
public final class SessionsModule {

    @Provides
    static MovableClock clock() {
        return new MovableClock();
    }

    @Provides
    static InMemorySessionStore store() {
        return new InMemorySessionStore();
    }

    @Provides
    static Sessions sessions(InMemorySessionStore store, MovableClock clock) {
        return Sessions.builder(store).clock(clock).idleTimeout(Duration.ofMinutes(30)).absoluteTimeout(Duration.ofHours(2)).build();
    }
}
