package dev.blackmarlin.mongo;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Feature;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Before the app accepts requests: runs generated Mongo migrations, then applies each repository's
 * validator and indexes.
 */
public final class MongoMigrationFeature implements Feature {
    private static final String ENABLED = "marlin.mongo.migrations.enabled";

    @Override
    public String name() {
        return "mongo-migrations";
    }

    @Override
    public void install(MarlinApp app) {
        Config config = app.config();
        boolean enabled = config.getBoolean(ENABLED, true);
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) {
            loader = MongoMigrationFeature.class.getClassLoader();
        }
        List<MongoMigrationDefinition> migrations = !enabled ? List.of()
            : ServiceLoader.load(MongoMigrationProvider.class, loader)
                .stream().flatMap(provider -> provider.get().migrations().stream()).toList();
        Mongo mongo = app.container().find(Mongo.class).orElse(null);
        if (mongo == null) {
            if (!migrations.isEmpty()) {
                throw new IllegalStateException(
                    "Mongo migrations were found, but the app has no Mongo provider. Add MongoModule to the root module imports"
                        + " and Mongo.class to its exports, or remove the migration classes.");
            }
            return;
        }
        // Migrations first, then the repositories' validators and indexes, so a migration can fix
        // the data (such as duplicates) that a new unique index or validator would refuse.
        app.beforeListen("MongoDB migrations and collections", () -> {
            if (enabled) {
                new MongoMigrationRunner().run(mongo, migrations);
            }
            mongo.applyCollections();
        });
    }
}
