package dev.blackmarlin.mongo;

import com.mongodb.MongoException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.CountOptions;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.LocalRequests;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.core.spi.Feature;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.bson.json.JsonMode;
import org.bson.json.JsonParseException;
import org.bson.json.JsonWriterSettings;

/**
 * The Dev UI's Documents section (ADR 0047 M3): each {@code @Document} record and MongoDB
 * repository from {@code META-INF/marlin/marlin-mongo.json}, which the processor writes. Installed
 * when the Dev UI is on ({@code marlin.dev.enabled}, on in the dev profile) and
 * {@code marlin.dev.data.enabled} isn't false; that part reads build output only.
 *
 * <p>The document browser has its own switch, {@code marlin.dev.documents.enabled}, and the SQL
 * console's rules: only in the dev profile, only for requests from this machine. It reads, never
 * writes: a filter on one declared collection, a bounded number of documents, a time limit on the
 * server, and no server-side JavaScript.
 */
public final class MongoDevFeature implements Feature {

    static final String CATALOG = "META-INF/marlin/marlin-mongo.json";
    static final String DEV_HEADER = "X-Marlin-Dev";
    /** Documents counted past the page before the browser stops counting. */
    static final int COUNT_LIMIT = 10_000;
    /** Operators that run JavaScript on the server, refused in a browser filter or sort. */
    static final Set<String> REFUSED = Set.of("$where", "$function", "$accumulator");
    private static final JsonWriterSettings RELAXED = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build();

    /** The browser's limits. */
    record Settings(int maxDocuments, Duration timeout) {

        static Settings of(Config config) {
            return new Settings(Math.clamp(config.getInt("marlin.dev.documents.max-documents", 50), 1, 500),
                config.getDuration("marlin.dev.documents.timeout", Duration.ofSeconds(5)));
        }

        Map<String, Object> describe() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("maxDocuments", maxDocuments);
            out.put("timeoutMs", timeout.toMillis());
            return out;
        }
    }

    @Override
    public String name() {
        return "mongo-dev";
    }

    @Override
    public void install(MarlinApp app) {
        Config config = app.config();
        boolean devUi = config.getBoolean("marlin.dev.enabled", config.hasProfile("dev"));
        boolean data = devUi && config.getBoolean("marlin.dev.data.enabled", true);
        // Checked first: the browser switched on outside dev stops the app, whatever else is off.
        boolean browser = browserEnabled(config, data);
        if (!data) {
            return;
        }
        ClassLoader loader = Thread.currentThread().getContextClassLoader() != null
            ? Thread.currentThread().getContextClassLoader() : MongoDevFeature.class.getClassLoader();
        Map<String, Object> catalog = catalog(loader);
        if (((List<?>) catalog.get("documents")).isEmpty()) {
            return;
        }
        Settings settings = browser ? Settings.of(config) : null;
        Set<String> collections = collections(catalog);
        app.internalRoute(HttpMethod.GET, "/_marlin/api/mongo", ctx -> {
            Map<String, Object> out = new LinkedHashMap<>(catalog);
            // The browser answers only this machine, so only this machine is told it's there.
            out.put("browser", settings != null && LocalRequests.fromThisMachine(ctx) ? settings.describe() : null);
            ctx.json(out);
        }, "marlin-mongo#catalog");
        if (settings == null) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/mongo/collections", ctx -> {
            guard(ctx, null);
            ctx.json(Map.of("collections", live(mongo(app), collections, settings)));
        }, "marlin-mongo#collections");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/mongo/find", ctx -> {
            guard(ctx, "browse documents");
            ctx.json(find(mongo(app), collections, settings, body(ctx)));
        }, "marlin-mongo#find");
    }

    /**
     * Whether the browser is on: by {@code marlin.dev.documents.enabled} (default: on with the Dev
     * UI), and only in the dev profile. Switched on in another profile, the app doesn't start.
     */
    public static boolean browserEnabled(Config config, boolean devUi) {
        boolean dev = config.hasProfile("dev");
        if (!dev && config.getBoolean("marlin.dev.documents.enabled", false)) {
            throw new ConfigException("marlin.dev.documents.enabled is on in the " + String.join(", ", config.profiles())
                + " profile. The MongoDB document browser only runs in dev; remove the key or set it to false.");
        }
        return devUi && dev && config.getBoolean("marlin.dev.documents.enabled", true);
    }

    private static void guard(Context ctx, String action) {
        if (!LocalRequests.fromThisMachine(ctx)) {
            throw new HttpStatusException(404, "Not found.");
        }
        if (action != null && ctx.header(DEV_HEADER).isEmpty()) {
            throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to " + action + "; the Dev UI does.");
        }
    }

    private static Mongo mongo(MarlinApp app) {
        return app.container().find(Mongo.class).orElseThrow(() -> new HttpStatusException(503,
            "No Mongo is provided, so there are no documents to browse. Provide one in a module (marlin add mongo writes it)."));
    }

    private static Map<?, ?> body(Context ctx) {
        try {
            return Json.parse(ctx.bodyText()) instanceof Map<?, ?> map ? map : Map.of();
        } catch (RuntimeException e) {
            throw new HttpStatusException(400, "The body isn't JSON. Send {\"collection\": \"orders\", \"filter\": \"{}\"}.");
        }
    }

    /** What the server has for each declared collection: whether it exists, about how many documents, its indexes. */
    static List<Map<String, Object>> live(Mongo mongo, Set<String> collections, Settings settings) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Set<String> existing = new LinkedHashSet<>(mongo.database().listCollectionNames()
                .maxTime(settings.timeout().toMillis(), TimeUnit.MILLISECONDS).into(new ArrayList<>()));
            for (String name : collections) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("collection", name);
                boolean exists = existing.contains(name);
                entry.put("exists", exists);
                List<Map<String, Object>> indexes = new ArrayList<>();
                if (exists) {
                    MongoCollection<Document> collection = mongo.database().getCollection(name);
                    entry.put("estimatedCount", collection.estimatedDocumentCount());
                    for (Document index : collection.listIndexes().maxTime(settings.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                        Map<String, Object> described = new LinkedHashMap<>();
                        described.put("name", index.getString("name"));
                        described.put("keys", index.get("key", Document.class).toJson(RELAXED));
                        described.put("unique", Boolean.TRUE.equals(index.getBoolean("unique")));
                        Document partial = index.get("partialFilterExpression", Document.class);
                        described.put("partial", partial == null ? "" : partial.toJson(RELAXED));
                        Object expire = index.get("expireAfterSeconds");
                        described.put("expireAfterSeconds", expire instanceof Number n ? n.longValue() : null);
                        indexes.add(described);
                    }
                } else {
                    entry.put("estimatedCount", 0);
                }
                entry.put("indexes", indexes);
                out.add(entry);
            }
        } catch (MongoException e) {
            throw new HttpStatusException(502, "MongoDB didn't answer: " + e.getMessage() + ". Check that it's running and mongo.url points at it.");
        }
        return out;
    }

    /**
     * One page of a declared collection, read-only: {@code {"collection", "filter", "sort", "skip",
     * "limit"}} with the filter and sort as MongoDB Extended JSON text.
     */
    static Map<String, Object> find(Mongo mongo, Set<String> collections, Settings settings, Map<?, ?> body) {
        if (!(body.get("collection") instanceof String name) || !collections.contains(name)) {
            throw new HttpStatusException(400, "Pick a collection a @Document record declares: " + String.join(", ", collections) + ".");
        }
        Document filter = parse(body.get("filter"), "filter", "{\"email\": \"ada@example.com\"}");
        Document sort = parse(body.get("sort"), "sort", "{\"_id\": -1}");
        int limit = Math.clamp(number(body.get("limit"), settings.maxDocuments()), 1, settings.maxDocuments());
        int skip = Math.clamp(number(body.get("skip"), 0), 0, 100_000);
        long timeout = settings.timeout().toMillis();
        long started = System.nanoTime();
        try {
            MongoCollection<Document> collection = mongo.database().getCollection(name);
            FindIterable<Document> found = collection.find(filter).skip(skip).limit(limit + 1)
                .maxTime(timeout, TimeUnit.MILLISECONDS);
            if (!sort.isEmpty()) {
                found = found.sort(sort);
            }
            List<String> documents = new ArrayList<>();
            boolean more = false;
            try (MongoCursor<Document> cursor = found.iterator()) {
                while (cursor.hasNext()) {
                    Document document = cursor.next();
                    if (documents.size() == limit) {
                        more = true;
                        break;
                    }
                    documents.add(document.toJson(RELAXED));
                }
            }
            long counted = collection.countDocuments(filter, new CountOptions().limit(COUNT_LIMIT + 1)
                .maxTime(timeout, TimeUnit.MILLISECONDS));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("collection", name);
            out.put("documents", documents);
            out.put("skip", skip);
            out.put("limit", limit);
            out.put("more", more);
            out.put("total", Math.min(counted, COUNT_LIMIT));
            out.put("totalCapped", counted > COUNT_LIMIT);
            out.put("tookMs", (System.nanoTime() - started) / 1_000_000);
            return out;
        } catch (com.mongodb.MongoExecutionTimeoutException e) {
            throw new HttpStatusException(408, "The read took longer than " + timeout + " ms and was stopped. Narrow the filter,"
                + " use an indexed field, or raise marlin.dev.documents.timeout.");
        } catch (MongoException e) {
            throw new HttpStatusException(400, "MongoDB refused the read: " + e.getMessage());
        }
    }

    /** Extended JSON text as a document, refusing operators that run JavaScript on the server. */
    static Document parse(Object value, String what, String example) {
        if (value == null || value instanceof String text && text.isBlank()) {
            return new Document();
        }
        if (!(value instanceof String text)) {
            throw new HttpStatusException(400, "Send the " + what + " as JSON text, such as " + example + ".");
        }
        Document parsed;
        try {
            parsed = Document.parse(text);
        } catch (JsonParseException | IllegalArgumentException e) {
            String reason = e.getMessage() == null ? "" : e.getMessage().replaceAll("[.\\s]+$", "");
            throw new HttpStatusException(400, "The " + what + " isn't a JSON object (" + reason + "). Write it like " + example + ".");
        }
        String refused = refused(parsed);
        if (refused != null) {
            throw new HttpStatusException(400, refused + " runs JavaScript on the server, so the document browser doesn't send it."
                + " Use query operators such as $eq, $in or $regex instead.");
        }
        return parsed;
    }

    private static String refused(Object value) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() instanceof String key && REFUSED.contains(key)) {
                    return key;
                }
                String nested = refused(entry.getValue());
                if (nested != null) {
                    return nested;
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                String nested = refused(item);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    private static int number(Object value, int fallback) {
        return value instanceof Number n ? (int) Math.min(Integer.MAX_VALUE, Math.max(Integer.MIN_VALUE, n.longValue())) : fallback;
    }

    private static Set<String> collections(Map<String, Object> catalog) {
        Set<String> out = new java.util.TreeSet<>();
        for (Object document : (List<?>) catalog.get("documents")) {
            if (document instanceof Map<?, ?> map && map.get("collection") instanceof String name) {
                out.add(name);
            }
        }
        return out;
    }

    /** The catalogs of every jar and the app, as one. */
    static Map<String, Object> catalog(ClassLoader loader) {
        List<Object> documents = new ArrayList<>();
        List<Object> repositories = new ArrayList<>();
        try {
            Enumeration<URL> files = loader.getResources(CATALOG);
            while (files.hasMoreElements()) {
                try (InputStream in = files.nextElement().openStream()) {
                    if (Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)) instanceof Map<?, ?> file) {
                        if (file.get("documents") instanceof List<?> list) {
                            documents.addAll(list);
                        }
                        if (file.get("repositories") instanceof List<?> list) {
                            repositories.addAll(list);
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Couldn't read " + CATALOG + ": " + e.getMessage()
                + ". Rebuild the app so the processor writes it again.", e);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("documents", documents);
        out.put("repositories", repositories);
        return out;
    }
}
