package dev.blackmarlin.ops.app;

import dev.blackmarlin.annotations.Module;

@Module(controllers = {HelloController.class, ReportsController.class})
public final class OpsTestModule {
}
