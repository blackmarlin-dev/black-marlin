package dev.blackmarlin.flyway;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.spi.Feature;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;

/**
 * Runs the SQL migrations in {@code src/main/resources/db/migration} when the app starts, before
 * the server accepts requests. Files are named {@code V<n>__<description>.sql}; {@code marlin g
 * migration} and {@code marlin g resource} create them. Each runs once, in version order, and
 * Flyway records it in the {@code flyway_schema_history} table.
 *
 * <p>Config, all optional:
 *
 * <pre>
 * marlin:
 *   flyway:
 *     enabled: true                        # false skips migrations
 *     datasource: db                       # reads db.url, db.user, db.password
 *     locations: classpath:db/migration    # comma-separated
 *     schemas: public                      # comma-separated; the first holds the history table
 *     baseline-on-migrate: false           # true to adopt a database that already has tables
 * </pre>
 *
 * <p>Without {@code db.url} there's nothing to migrate, and the app starts normally.
 */
public final class FlywayFeature implements Feature {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.migrations");
    static final String PREFIX = "marlin.flyway.";

    /** Called by Black Marlin through {@link java.util.ServiceLoader}. */
    public FlywayFeature() {
    }

    @Override
    public String name() {
        return "flyway";
    }

    @Override
    public void install(MarlinApp app) {
        Config config = app.config();
        if (!config.getBoolean(PREFIX + "enabled", true)) {
            LOG.log(System.Logger.Level.DEBUG, "Migrations are off (marlin.flyway.enabled: false)");
            return;
        }
        String datasource = config.getString(PREFIX + "datasource", "db");
        Optional<String> url = config.get(datasource + ".url").filter(u -> !u.isBlank());
        if (url.isEmpty()) {
            if (config.get(PREFIX + "enabled").isPresent()) {
                throw new ConfigException("marlin.flyway.enabled is true, but " + datasource + ".url isn't set. Set "
                    + datasource + ".url (or " + envName(datasource + ".url") + "), or point marlin.flyway.datasource"
                    + " at the prefix your database config uses.");
            }
            LOG.log(System.Logger.Level.DEBUG, "No " + datasource + ".url, so there are no migrations to run");
            return;
        }
        app.beforeListen("migrations", () -> migrate(config, datasource, url.get()));
    }

    /**
     * Migrates the database to the newest version.
     *
     * @return what Flyway did
     */
    static MigrateResult migrate(Config config, String datasource, String url) {
        long start = System.nanoTime();
        FluentConfiguration flyway = Flyway.configure()
            .dataSource(url, config.get(datasource + ".user").orElse(null), config.get(datasource + ".password").orElse(null))
            .locations(list(config.getString(PREFIX + "locations", "classpath:db/migration")))
            .baselineOnMigrate(config.getBoolean(PREFIX + "baseline-on-migrate", false))
            // clean() drops every object in the schemas; never reachable from config by accident.
            .cleanDisabled(true);
        config.get(PREFIX + "schemas").ifPresent(s -> flyway.schemas(list(s)));
        MigrateResult result;
        try {
            result = flyway.load().migrate();
        } catch (FlywayException e) {
            throw new IllegalStateException(explain(e, datasource, url), e);
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        String version = result.targetSchemaVersion != null ? result.targetSchemaVersion : result.initialSchemaVersion;
        if (result.migrationsExecuted > 0) {
            String applied = result.migrations.stream()
                .map(m -> (m.version == null || m.version.isEmpty() ? "R" : "V" + m.version) + " " + m.description)
                .collect(Collectors.joining(", "));
            LOG.log(System.Logger.Level.INFO, "Applied " + result.migrationsExecuted
                + (result.migrationsExecuted == 1 ? " migration" : " migrations") + " in " + ms + " ms (" + applied
                + "); the database is at version " + version);
        } else if (version != null) {
            LOG.log(System.Logger.Level.INFO, "Database is up to date at version " + version);
        } else {
            LOG.log(System.Logger.Level.INFO, "No migrations to run in " + config.getString(PREFIX + "locations",
                "classpath:db/migration"));
        }
        return result;
    }

    /** Flyway's message plus what to do about it. */
    static String explain(FlywayException e, String datasource, String url) {
        String keys = datasource + ".url, " + datasource + ".user and " + datasource + ".password ("
            + envName(datasource + ".url") + ", " + envName(datasource + ".user") + ", " + envName(datasource + ".password")
            + " in .env)";
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().strip();
        if (message.contains("Unsupported Database")) {
            return "Flyway can't migrate this database: " + firstLine(message) + ". Add Flyway's module for it, for"
                + " example runtimeOnly(\"org.flywaydb:flyway-database-postgresql\") in build.gradle.kts.";
        }
        if (connectionFailed(e)) {
            return "Can't connect to the database at " + url + " to run migrations: " + rootMessage(e) + ". Start the"
                + " database, check " + keys + ", or turn migrations off with marlin.flyway.enabled: false.";
        }
        return "Database migration failed: " + message + "\nFix the migration in src/main/resources/db/migration. If"
            + " it already ran somewhere, don't edit it: add a new migration that makes the change.";
    }

    private static boolean connectionFailed(Throwable e) {
        String message = String.valueOf(e.getMessage());
        if (message.contains("Unable to obtain connection") || message.contains("Unable to obtain Jdbc connection")) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
                return true;
            }
        }
        return false;
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return firstLine(String.valueOf(root.getMessage()));
    }

    private static String firstLine(String text) {
        String line = text.strip().lines().findFirst().orElse("");
        return line.endsWith(".") ? line.substring(0, line.length() - 1) : line;
    }

    private static String[] list(String value) {
        return Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    private static String envName(String key) {
        return key.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }
}
