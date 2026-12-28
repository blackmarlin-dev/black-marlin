package dev.blackmarlin.events.app;

import dev.blackmarlin.annotations.Module;

@Module(providers = {Listeners.class, FakeTransactions.class})
public final class AppModule {
}
