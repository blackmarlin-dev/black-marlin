package dev.blackmarlin.cache.app;

import dev.blackmarlin.annotations.Module;

/** A cached service behind a route, without tenants. */
@Module(providers = Catalogue.class, controllers = ProductsController.class)
public final class EtagTestModule {
}
