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
 * What the Dev UI's Data section shows: each {@code @Table} record with its columns, markers,
 * relations and indexes, and each repository method with the SQL it runs. Written to
 * {@code META-INF/marlin/marlin-data.json}; only marlin-data reads it, in dev.
 */
final class DataCatalog {

    static final String FILE = "META-INF/marlin/marlin-data.json";

    /**
     * One record component: its column, Java and SQL types, and what Black Marlin does with it.
     *
     * @param sqlType the snapshot's type, or null without a snapshot
     * @param markers such as {@code id}, {@code version}, {@code tenant}, {@code encrypted}
     * @param values  for an enum, what the column holds: its {@code @Stored} values, or its
     *                constants' names; null for anything else. {@code marlin seed} picks from them.
     */
    record Column(String component, String javaType, String column, String sqlType, Boolean nullable, String defaultValue,
                  List<String> markers, List<String> values) {
    }

    /** A declared @Index or @Unique. */
    record Declared(String name, String definition, boolean unique) {
    }

    record Entity(String name, String type, String table, List<Column> columns, List<Declared> declared,
                  SchemaCheck.TableView snapshot) {
    }

    /** One SQL statement a repository runs, by the constant the generated class keeps it in. */
    record Statement(String name, String sql) {
    }

    /**
     * @param kind {@code query} for @Query, {@code derived} for a name like findByEmail, {@code loads}
     *             for a method that loads a result shape for rows it's given
     * @param statements the names of the statements it runs, in {@link Repository#statements}
     */
    record Method(String name, String signature, String kind, List<String> statements) {
    }

    /**
     * @param builtIn the statements of CrudRepository's methods (findById, insert, ...)
     */
    record Repository(String name, String type, String entity, boolean softDelete, List<Statement> statements,
                      List<String> builtIn, List<Method> methods) {
    }

    /** By qualified name, so the file is the same however the compiler orders the types. */
    private final Map<String, Entity> entities = new TreeMap<>();
    private final Map<String, Repository> repositories = new TreeMap<>();

    void entity(Entity entity) {
        entities.putIfAbsent(entity.type(), entity);
    }

    void repository(Repository repository) {
        repositories.put(repository.type(), repository);
    }

    boolean isEmpty() {
        return repositories.isEmpty();
    }

    void write(ProcessingEnvironment env, SchemaCheck.Summary summary) {
        if (isEmpty()) {
            return;
        }
        try {
            FileObject file = env.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", FILE);
            try (Writer w = file.openWriter()) {
                w.write(json(summary));
            }
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "Couldn't write " + FILE + " for the Dev UI: "
                + e.getMessage() + ". Check that the build folder is writable.");
        }
    }

    String json(SchemaCheck.Summary summary) {
        StringBuilder s = new StringBuilder("{\"version\": 1,\n\"schema\": ");
        if (summary == null) {
            s.append("null");
        } else {
            s.append("{\"postgres\": ").append(str(summary.postgres())).append(", \"migrations\": ")
                .append(strings(summary.migrations())).append(", \"tables\": ").append(strings(summary.tables())).append('}');
        }
        s.append(",\n\"entities\": [");
        String sep = "\n  ";
        for (Entity e : entities.values()) {
            s.append(sep);
            sep = ",\n  ";
            s.append("{\"name\": ").append(str(e.name())).append(", \"type\": ").append(str(e.type()))
                .append(", \"table\": ").append(str(e.table())).append(", \"columns\": [");
            for (int i = 0; i < e.columns().size(); i++) {
                Column c = e.columns().get(i);
                s.append(i == 0 ? "" : ", ").append("{\"component\": ").append(str(c.component()))
                    .append(", \"javaType\": ").append(str(c.javaType())).append(", \"column\": ").append(str(c.column()))
                    .append(", \"sqlType\": ").append(str(c.sqlType())).append(", \"nullable\": ").append(c.nullable())
                    .append(", \"default\": ").append(str(c.defaultValue())).append(", \"markers\": ")
                    .append(strings(c.markers())).append(", \"values\": ")
                    .append(c.values() == null ? "null" : strings(c.values())).append('}');
            }
            s.append("], \"declaredIndexes\": [");
            for (int i = 0; i < e.declared().size(); i++) {
                Declared d = e.declared().get(i);
                s.append(i == 0 ? "" : ", ").append("{\"name\": ").append(str(d.name())).append(", \"definition\": ")
                    .append(str(d.definition())).append(", \"unique\": ").append(d.unique()).append('}');
            }
            s.append("], \"snapshot\": ");
            SchemaCheck.TableView t = e.snapshot();
            if (t == null) {
                s.append("null");
            } else {
                s.append("{\"primaryKey\": ").append(strings(t.primaryKey())).append(", \"references\": ").append(links(t.out()))
                    .append(", \"referencedBy\": ").append(links(t.in())).append(", \"indexes\": ");
                if (t.indexes() == null) {
                    s.append("null");
                } else {
                    List<String> out = new ArrayList<>();
                    t.indexes().forEach(i -> out.add("{\"name\": " + str(i.name()) + ", \"definition\": " + str(i.definition())
                        + ", \"unique\": " + i.unique() + "}"));
                    s.append('[').append(String.join(", ", out)).append(']');
                }
                s.append('}');
            }
            s.append('}');
        }
        s.append("\n],\n\"repositories\": [");
        sep = "\n  ";
        for (Repository r : repositories.values()) {
            s.append(sep);
            sep = ",\n  ";
            s.append("{\"name\": ").append(str(r.name())).append(", \"type\": ").append(str(r.type()))
                .append(", \"entity\": ").append(str(r.entity())).append(", \"softDelete\": ").append(r.softDelete())
                .append(",\n   \"statements\": {");
            for (int i = 0; i < r.statements().size(); i++) {
                Statement st = r.statements().get(i);
                s.append(i == 0 ? "\n    " : ",\n    ").append(str(st.name())).append(": ").append(str(st.sql()));
            }
            s.append("},\n   \"builtIn\": ").append(strings(r.builtIn())).append(",\n   \"methods\": [");
            for (int i = 0; i < r.methods().size(); i++) {
                Method m = r.methods().get(i);
                s.append(i == 0 ? "\n    " : ",\n    ").append("{\"name\": ").append(str(m.name())).append(", \"signature\": ")
                    .append(str(m.signature())).append(", \"kind\": ").append(str(m.kind())).append(", \"statements\": ")
                    .append(strings(m.statements())).append('}');
            }
            s.append("]}");
        }
        s.append("\n]}\n");
        return s.toString();
    }

    private static String links(List<SchemaCheck.LinkView> links) {
        List<String> out = new ArrayList<>();
        links.forEach(l -> out.add("{\"table\": " + str(l.table()) + ", \"column\": " + str(l.column()) + ", \"target\": "
            + str(l.target()) + ", \"references\": " + str(l.references()) + "}"));
        return "[" + String.join(", ", out) + "]";
    }

    private static String strings(List<String> values) {
        return "[" + String.join(", ", values.stream().map(DataCatalog::str).toList()) + "]";
    }

    private static String str(String value) {
        return value == null ? "null" : SchemaCheck.quote(value);
    }
}
