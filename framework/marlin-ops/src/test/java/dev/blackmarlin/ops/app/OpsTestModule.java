package dev.blackmarlin.ops.app;

import dev.blackmarlin.annotations.Module;

@Module(controllers = {HelloController.class, ReportsController.class}, providers = Audited.class)
public final class OpsTestModule {
}
