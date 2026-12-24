package dev.blackmarlin.flags.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.flags.DatabaseFlagStore;
import dev.blackmarlin.flags.Flags;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Flags from application-test.yml and an in-memory database, as `marlin add flags` wires them. */
@Module(providers = Toggle.class, controllers = {FlagsController.class, CheckoutController.class})
public final class FlagsTestModule {

    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:flags-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = Flags.class.getResourceAsStream("marlin_flags.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^\\s*--.*$", "");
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
    static Flags flags(Db db, Config config) {
        return Flags.builder(new DatabaseFlagStore(db)).fromConfig(config).build();
    }
}
