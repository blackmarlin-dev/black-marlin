package dev.blackmarlin.queue.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.queue.Queues;

@Module(providers = {Mailer.class, Signups.class})
public final class AppModule {

    @Provides
    static Queues queues(Config config) {
        return Queues.builder().fromConfig(config).build();
    }
}
