package dev.blackmarlin.grpc.app;

import dev.blackmarlin.annotations.Module;

@Module(providers = Greetings.class, controllers = Greeter.class)
public final class AppModule {
}
