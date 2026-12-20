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
 * false. It reads build output only: no connection, no SQL.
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
        boolean dev = config.getBoolean("marlin.dev.enabled", config.hasProfile("dev"));
        if (!dev || !config.getBoolean("marlin.dev.data.enabled", true)) {
            return;
        }
        ClassLoader loader = Thread.currentThread().getContextClassLoader() != null
            ? Thread.currentThread().getContextClassLoader() : DataFeature.class.getClassLoader();
        app.internalRoute(HttpMethod.GET, "/_marlin/api/data", ctx -> ctx.json(catalog(loader)), "marlin-data#catalog");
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
