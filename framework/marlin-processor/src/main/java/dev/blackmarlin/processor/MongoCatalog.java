package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.annotation.processing.ProcessingEnvironment;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.StandardLocation;

/**
 * What the Dev UI's Documents section shows (ADR 0047 M3): each {@code @Document} record with its
 * stored fields, markers, indexes and validator, and each MongoDB repository method with the filter
 * or pipeline it sends. Written to {@code META-INF/marlin/marlin-mongo.json}; only marlin-mongo
 * reads it, in dev.
 */
final class MongoCatalog {

    static final String FILE = "META-INF/marlin/marlin-mongo.json";

    /**
     * One record component and the field it's stored as.
     *
     * @param markers such as {@code id}, {@code version}, {@code tenant}, {@code deletedAt}, {@code ref},
     *                {@code encrypted} or {@code searchable} (an encrypted field with a hash)
     * @param ref the referenced document's record, for {@code @Ref}; otherwise null
     */
    record Field(String component, String field, String javaType, List<String> markers, String ref) {
    }

    /**
     * @param keys the index keys as JSON, such as {@code {"status": 1, "createdAt": -1}}
     * @param partial the partial filter JSON, or empty
     * @param expireAfter an ISO-8601 duration for a TTL index, or null
     */
    record Index(String name, String keys, boolean unique, String partial, String expireAfter) {
    }

    record Document(String name, String type, String collection, List<Field> fields, List<Index> indexes, String schema) {
    }

    /**
     * @param kind {@code derived} for a name like findByEmail, {@code query} for @Query, {@code aggregate}
     *             for @Aggregate
     * @param filter the filter it sends, with {@code ?0} for the first argument; null for an aggregate
     * @param pipeline the aggregate's stages; empty otherwise
     */
    record Method(String name, String signature, String kind, String filter, List<String> pipeline) {
    }

    /**
     * @param builtIn the methods of CrudRepository (and SoftDeleteRepository) it has
     */
    record Repository(String name, String type, String document, boolean softDelete, boolean tenantScoped,
                      List<String> builtIn, List<Method> methods) {
    }

    /** By qualified name, so the file is the same however the compiler orders the types. */
    private final Map<String, Document> documents = new TreeMap<>();
    private final Map<String, Repository> repositories = new TreeMap<>();

    void document(Document document) {
        documents.putIfAbsent(document.type(), document);
    }

    void repository(Repository repository) {
        repositories.put(repository.type(), repository);
    }

    void write(ProcessingEnvironment env) {
        if (documents.isEmpty() && repositories.isEmpty()) {
            return;
        }
        try {
            FileObject file = env.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", FILE);
            try (Writer w = file.openWriter()) {
                w.write(json());
            }
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "Couldn't write " + FILE + " for the Dev UI: "
                + e.getMessage() + ". Check that the build folder is writable.");
        }
    }

    String json() {
        StringBuilder s = new StringBuilder("{\"version\": 1,\n\"documents\": [");
        String sep = "\n  ";
        for (Document d : documents.values()) {
            s.append(sep);
            sep = ",\n  ";
            s.append("{\"name\": ").append(str(d.name())).append(", \"type\": ").append(str(d.type()))
                .append(", \"collection\": ").append(str(d.collection())).append(",\n   \"fields\": [");
            for (int i = 0; i < d.fields().size(); i++) {
                Field f = d.fields().get(i);
                s.append(i == 0 ? "" : ", ").append("{\"component\": ").append(str(f.component()))
                    .append(", \"field\": ").append(str(f.field())).append(", \"javaType\": ").append(str(f.javaType()))
                    .append(", \"markers\": ").append(strings(f.markers())).append(", \"ref\": ").append(str(f.ref()))
                    .append('}');
            }
            s.append("],\n   \"indexes\": [");
            for (int i = 0; i < d.indexes().size(); i++) {
                Index x = d.indexes().get(i);
                s.append(i == 0 ? "" : ", ").append("{\"name\": ").append(str(x.name())).append(", \"keys\": ")
                    .append(str(x.keys())).append(", \"unique\": ").append(x.unique()).append(", \"partial\": ")
                    .append(str(x.partial())).append(", \"expireAfter\": ").append(str(x.expireAfter())).append('}');
            }
            s.append("],\n   \"schema\": ").append(str(d.schema())).append('}');
        }
        s.append("\n],\n\"repositories\": [");
        sep = "\n  ";
        for (Repository r : repositories.values()) {
            s.append(sep);
            sep = ",\n  ";
            s.append("{\"name\": ").append(str(r.name())).append(", \"type\": ").append(str(r.type()))
                .append(", \"document\": ").append(str(r.document())).append(", \"softDelete\": ").append(r.softDelete())
                .append(", \"tenantScoped\": ").append(r.tenantScoped())
                .append(",\n   \"builtIn\": ").append(strings(r.builtIn())).append(",\n   \"methods\": [");
            for (int i = 0; i < r.methods().size(); i++) {
                Method m = r.methods().get(i);
                s.append(i == 0 ? "\n    " : ",\n    ").append("{\"name\": ").append(str(m.name()))
                    .append(", \"signature\": ").append(str(m.signature())).append(", \"kind\": ").append(str(m.kind()))
                    .append(", \"filter\": ").append(str(m.filter())).append(", \"pipeline\": ")
                    .append(strings(m.pipeline())).append('}');
            }
            s.append("]}");
        }
        s.append("\n]}\n");
        return s.toString();
    }

    /** {@code java.util.Optional<shop.Order>} as {@code Optional<Order>}: the catalog is read by people. */
    static String shortType(String type) {
        return type.replaceAll("\\b(?:[a-z_][\\w]*\\.)+([A-Za-z_])", "$1");
    }

    private static String strings(List<String> values) {
        List<String> out = new ArrayList<>();
        values.forEach(v -> out.add(str(v)));
        return "[" + String.join(", ", out) + "]";
    }

    private static String str(String value) {
        return value == null ? "null" : SchemaCheck.quote(value);
    }
}
