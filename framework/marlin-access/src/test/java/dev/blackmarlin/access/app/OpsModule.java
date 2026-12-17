package dev.blackmarlin.access.app;

import dev.blackmarlin.access.AccessAdmin;
import dev.blackmarlin.access.DatabaseAccessSource;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

@Module(controllers = OpsController.class)
public final class OpsModule {

    /** An in-memory database with the marlin-access tables, as the migration creates them. */
    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:access-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = DatabaseAccessSource.class.getResourceAsStream("marlin_access.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return db;
    }

    @Provides
    static DatabaseAccessSource access(Db db, Config config) {
        return DatabaseAccessSource.builder(db).fromConfig(config).build();
    }

    @Provides
    static AccessAdmin admin(DatabaseAccessSource access) {
        return access.admin();
    }
}
