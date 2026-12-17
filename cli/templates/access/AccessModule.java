package {{basePkg}}.access;

import dev.blackmarlin.access.AccessAdmin;
import dev.blackmarlin.access.DatabaseAccessSource;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
{{dbModuleImport}}
/**
 * Who holds which roles and permissions, from the database: roles granted to users, permissions
 * granted to roles, role inheritance and the members of stored groups. Routes still say what they
 * require in code. Grant access with AccessAdmin, or with SQL in a migration. Added by
 * `marlin add access`.
 */
@Module(imports = {{dbModule}}.class, exports = AccessAdmin.class)
public final class AccessModule {

    @Provides
    static DatabaseAccessSource accessSource(Db db, Config config) {
        return DatabaseAccessSource.builder(db).fromConfig(config).build();
    }

    @Provides
    static AccessAdmin accessAdmin(DatabaseAccessSource accessSource) {
        return accessSource.admin();
    }
}
