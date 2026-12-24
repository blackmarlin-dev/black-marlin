package {{basePkg}}.flags;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.flags.DatabaseFlagStore;
import dev.blackmarlin.flags.Flags;
{{dbModuleImport}}
/**
 * Feature flags (ADR 0060): inject Flags and ask flags.on("new-checkout"), or put @Flag("new-checkout")
 * on a route so it answers 404 while the flag is off for the caller. Flags under marlin.flags in
 * application.yml are fixed for a deployment; flags in marlin_flags change at runtime through
 * FlagsController or the Dev UI. Added by `marlin add flags`.
 */
@Module(imports = {{dbModule}}.class, controllers = FlagsController.class, exports = Flags.class)
public final class FlagsModule {

    /** With tenancy, add .tenant(tenants::current) for flags that name tenants. */
    @Provides
    static Flags flags(Db db, Config config) {
        return Flags.builder(new DatabaseFlagStore(db)).fromConfig(config).build();
    }
}
