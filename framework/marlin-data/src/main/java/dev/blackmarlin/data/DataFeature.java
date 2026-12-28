package dev.blackmarlin.data;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Feature;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Dev UI's Data section (ADR 0042): the {@code @Table} records and repositories the processor
 * described in {@code META-INF/marlin/marlin-data.json}. Installed only when the Dev UI is on
 * ({@code marlin.dev.enabled}, on in the dev profile) and {@code marlin.dev.data.enabled} isn't
 * false. That part reads build output only: no connection, no SQL. The SQL console
 * ({@link DataConsole}) has its own switch, {@code marlin.dev.console.enabled}, and runs only in
 * the dev profile.
 */
public final class DataFeature implements Feature {

    static final String CATALOG = "META-INF/marlin/marlin-data.json";

    @Override
    public String name() {
        return "data";
    }

    @Override
    public void install(MarlinApp app) {
        Config config = app.config();
        ClassLoader loader = Thread.currentThread().getContextClassLoader() != null
            ? Thread.currentThread().getContextClassLoader() : DataFeature.class.getClassLoader();
        // marlin.audit (ADR 0090): the modules are wired, so every repository has its level.
        Audits.startup(app.container(), config, () -> tables(catalog(loader)));
        // `marlin seed` (ADR 0060): registered whatever the Dev UI switches say; it runs only when asked.
        app.command("seed", "fills the database with made-up rows", () -> Seed.run(app, loader));
        boolean devUi = config.getBoolean("marlin.dev.enabled", config.hasProfile("dev"));
        // Checked first: the console switched on outside dev stops the app, whatever else is off.
        boolean console = DataConsole.enabled(config, devUi && config.getBoolean("marlin.dev.data.enabled", true));
        if (!devUi || !config.getBoolean("marlin.dev.data.enabled", true)) {
            return;
        }
        DataConsole.Settings settings = console ? DataConsole.Settings.of(config) : null;
        if (console) {
            new DataConsole(() -> app.container().find(Db.class).orElse(null), settings).install(app);
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/data", ctx -> {
            Map<String, Object> out = catalog(loader);
            // The console answers only this machine, so only this machine is told it's there.
            out.put("console", settings != null && DataConsole.local(ctx) ? settings.describe() : null);
            ctx.json(out);
        }, "marlin-data#catalog");
    }

    /** The tables of the catalog's entities. */
    static java.util.Set<String> tables(Map<String, Object> catalog) {
        java.util.Set<String> tables = new java.util.TreeSet<>();
        if (catalog.get("entities") instanceof List<?> entities) {
            for (Object entity : entities) {
                if (entity instanceof Map<?, ?> fields && fields.get("table") instanceof String table) {
                    tables.add(table);
                }
            }
        }
        return tables;
    }

    /**
     * The catalogs of every jar and the app, as one: their entities and repositories together, and
     * the first schema summary (the app's, since a library has no snapshot of the app's database).
     */
    static Map<String, Object> catalog(ClassLoader loader) {
        List<Object> entities = new ArrayList<>();
        List<Object> repositories = new ArrayList<>();
        Object schema = null;
        try {
            Enumeration<URL> files = loader.getResources(CATALOG);
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    if (Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)) instanceof Map<?, ?> file) {
                        if (file.get("entities") instanceof List<?> list) {
                            entities.addAll(list);
                        }
                        if (file.get("repositories") instanceof List<?> list) {
                            repositories.addAll(list);
                        }
                        if (schema == null) {
                            schema = file.get("schema");
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't read " + CATALOG + ": " + e.getMessage()
                + ". Rebuild the app so the processor writes it again.", e);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema", schema);
        out.put("entities", entities);
        out.put("repositories", repositories);
        return out;
    }
}
