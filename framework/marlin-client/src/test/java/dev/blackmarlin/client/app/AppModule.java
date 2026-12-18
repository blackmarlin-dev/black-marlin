package dev.blackmarlin.client.app;

import dev.blackmarlin.annotations.Module;

@Module(providers = {GitHub.class, Internal.class}, controllers = StarsController.class)
public final class AppModule {
}
