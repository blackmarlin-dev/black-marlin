package dev.blackmarlin.gateway.app;

import dev.blackmarlin.annotations.Module;

@Module(providers = StampFilter.class, controllers = HomeController.class)
public final class GatewayAppModule {
}
