package dev.blackmarlin.cache.app;

import dev.blackmarlin.annotations.Module;

/** Public and admin routes with tags, and tenants from a header, for live changes. */
@Module(providers = {Catalogue.class, HeaderTenant.class}, controllers = {StockController.class, ReportsController.class})
public final class LiveTestModule {
}
