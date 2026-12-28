package dev.blackmarlin.processor;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.tools.Diagnostic;

/**
 * {@code @Index} and {@code @Unique} on a {@code @Table} record: read, checked on their own and
 * named. {@link SchemaCheck} compares them with the snapshot and drafts the missing ones.
 */
final class Indexes {

    private static final String INDEX = RepositoryGenerator.D + "Index";
    private static final String UNIQUE = RepositoryGenerator.D + "Unique";
    private static final Pattern ENTRY = Pattern.compile("\\s*([A-Za-z_$][A-Za-z0-9_$]*)(?:\\s+(asc|desc))?\\s*",
        Pattern.CASE_INSENSITIVE);
    /** Postgres keeps at most 63 bytes of a name and shortens longer ones. */
    private static final int MAX_NAME = 63;

    /**
     * One declared index.
     *
     * @param components the record's components, in order
     * @param columns    their columns, as Postgres folds them
     * @param descending per column, whether it's sorted descending
     * @param method     {@code btree}, {@code hash}, {@code gin}, {@code gist} or {@code brin}
     * @param where      the partial index's predicate, or ""
     * @param label      how messages name it, such as {@code @Unique on User.email}
     */
    record Declared(String name, List<String> components, List<String> columns, List<Boolean> descending, boolean unique,
                    String method, String where, Element element, String label, String message) {

        /** {@code (tenant_id, created_at desc)}, with the method and predicate when they aren't the defaults. */
        String definition() {
            return (method.equals("btree") ? "" : "using " + method + " ") + "(" + columnList() + ")"
                + (where.isEmpty() ? "" : " where " + where);
        }

        private String columnList() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < columns.size(); i++) {
                out.add(columns.get(i) + (descending.get(i) ? " desc" : ""));
            }
            return String.join(", ", out);
        }

        /** The statement that creates it on {@code table}. */
        String create(String table) {
            return "create " + (unique ? "unique " : "") + "index " + name + " on " + table
                + (method.equals("btree") ? "" : " using " + method) + " (" + columnList() + ")"
                + (where.isEmpty() ? "" : " where " + where) + ";";
        }
    }

    private Indexes() {
    }

    /**
     * The indexes {@code type} declares, on the record and its components; null after reporting
     * what's wrong through {@code fail}.
     *
     * @param table      the table, as {@code @Table} names it
     * @param columns    each component's column
     * @param deletedAt  the {@code @DeletedAt} column, or null
     */
    static List<Declared> read(ProcessingEnvironment env, TypeElement type, String table, Map<String, String> columns,
                               String deletedAt, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        List<Declared> out = new ArrayList<>();
        boolean ok = true;
        for (AnnotationMirror mirror : declared(type)) {
            Declared d = one(env, mirror, type, null, simple, table, columns, fail);
            ok &= d != null;
            if (d != null) {
                out.add(d);
            }
        }
        for (RecordComponentElement component : type.getRecordComponents()) {
            for (AnnotationMirror mirror : declared(component)) {
                Declared d = one(env, mirror, component, component.getSimpleName().toString(), simple, table, columns, fail);
                ok &= d != null;
                if (d != null) {
                    out.add(d);
                }
            }
            // @Column(unique = true) is @Unique on the component, unless it has one already (ADR 0083).
            String c = component.getSimpleName().toString();
            if (ColumnRules.of(env, component).unique() && columns.containsKey(c)
                && out.stream().noneMatch(d -> d.unique() && d.where().isEmpty() && d.components().equals(List.of(c)))) {
                String base = table.contains(".") ? table.substring(table.indexOf('.') + 1) : table;
                String column = columns.get(c).toLowerCase(Locale.ROOT);
                out.add(new Declared(base.toLowerCase(Locale.ROOT) + "_" + column + "_key", List.of(c), List.of(column),
                    List.of(false), true, "btree", "", component, "@Column(unique = true) on " + simple + "." + c, ""));
            }
        }
        Set<String> names = new HashSet<>();
        for (Declared d : out) {
            if (!names.add(d.name())) {
                fail.accept(d.element(), simple + " declares two indexes named " + d.name() + ". Give one of them another"
                    + " name = \"...\".");
                ok = false;
            }
        }
        if (!ok) {
            return null;
        }
        if (deletedAt != null) {
            for (Declared d : out) {
                if (d.unique() && d.where().isEmpty()) {
                    env.getMessager().printMessage(Diagnostic.Kind.WARNING, d.label() + " also counts deleted rows, so a"
                        + " deleted " + simple + " keeps its " + String.join(" and ", d.components()) + " taken. Add where = \""
                        + deletedAt + " is null\" to count only live rows.", d.element());
                }
            }
        }
        return out;
    }

    /**
     * A Java name as words, as marlin-data's {@code Repositories.words} writes them at runtime:
     * {@code BookmarkList} is "bookmark list", {@code ownerId} "owner ID".
     */
    static String words(String name) {
        List<String> words = new ArrayList<>();
        for (String word : name.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|_")) {
            String lower = word.toLowerCase(Locale.ROOT);
            if (!lower.isEmpty()) {
                words.add(ACRONYMS.contains(lower) ? lower.toUpperCase(Locale.ROOT) : lower);
            }
        }
        return String.join(" ", words);
    }

    private static final java.util.Set<String> ACRONYMS = java.util.Set.of("id", "url", "uri", "ip", "sku", "iban", "isbn",
        "api", "dns", "vat", "ean", "upc");

    /** The 409 details unique indexes' {@code @Unique(message)} give, by the index's name in the database. */
    static Map<String, String> conflicts(List<Declared> declared, Map<String, String> actualNames) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Declared d : declared) {
            if (d.unique() && !d.message().isEmpty()) {
                out.put(actualNames.getOrDefault(d.name(), d.name()), d.message());
            }
        }
        return out;
    }

    /** The unique indexes, by name, with their components: what a 409 names. */
    static Map<String, List<String>> uniques(List<Declared> declared, Map<String, String> actualNames) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Declared d : declared) {
            if (d.unique()) {
                out.put(actualNames.getOrDefault(d.name(), d.name()), d.components());
            }
        }
        return out;
    }

    /** The @Index and @Unique annotations on {@code element}, single or repeated. */
    private static List<AnnotationMirror> declared(Element element) {
        List<AnnotationMirror> out = new ArrayList<>();
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            String name = ((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().toString();
            if (name.equals(INDEX) || name.equals(UNIQUE)) {
                out.add(mirror);
            } else if (name.equals(INDEX + ".List") || name.equals(UNIQUE + ".List")) {
                for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e : mirror.getElementValues().entrySet()) {
                    if (e.getValue().getValue() instanceof List<?> items) {
                        for (Object item : items) {
                            if (item instanceof AnnotationValue v && v.getValue() instanceof AnnotationMirror m) {
                                out.add(m);
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static Declared one(ProcessingEnvironment env, AnnotationMirror mirror, Element element, String component,
                                String simple, String table, Map<String, String> columns, BiConsumer<Element, String> fail) {
        boolean isUnique = ((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(UNIQUE);
        Map<String, Object> values = new LinkedHashMap<>();
        env.getElementUtils().getElementValuesWithDefaults(mirror)
            .forEach((k, v) -> values.put(k.getSimpleName().toString(), v.getValue()));
        String annotation = isUnique ? "@Unique" : "@Index";
        String label = annotation + " on " + simple + (component == null ? "" : "." + component);
        List<String> entries = new ArrayList<>();
        if (values.get("value") instanceof List<?> list) {
            list.forEach(v -> entries.add(String.valueOf(((AnnotationValue) v).getValue())));
        }
        boolean unique = isUnique || Boolean.TRUE.equals(values.get("unique"));
        String method = values.get("using") instanceof VariableElement e ? e.getSimpleName().toString().toLowerCase(Locale.ROOT)
            : "btree";
        String where = String.valueOf(values.getOrDefault("where", "")).strip();
        String name = String.valueOf(values.getOrDefault("name", "")).strip();
        String message = String.valueOf(values.getOrDefault("message", "")).strip();

        if (component != null && !entries.isEmpty()) {
            fail.accept(element, label + " covers that component, so it takes no names, but it has {\"" + String.join("\", \"",
                entries) + "\"}. Remove them, or move the " + annotation + " to the record to cover several components.");
            return null;
        }
        if (component == null && entries.isEmpty()) {
            fail.accept(element, label + " needs the components it covers, such as " + annotation + "({\"tenantId\", \"email\"})."
                + " Or put " + annotation + " on the component itself.");
            return null;
        }
        if (component != null) {
            entries.add(component);
        }
        List<String> components = new ArrayList<>();
        List<String> cols = new ArrayList<>();
        List<Boolean> descending = new ArrayList<>();
        List<String> known = List.copyOf(columns.keySet());
        for (String entry : entries) {
            Matcher m = ENTRY.matcher(entry);
            if (!m.matches()) {
                fail.accept(element, label + " has \"" + entry + "\". Write a component name, optionally followed by asc or"
                    + " desc, such as \"createdAt desc\".");
                return null;
            }
            String c = m.group(1);
            if (!columns.containsKey(c)) {
                fail.accept(element, label + " names " + c + ", which " + simple + " has no component for"
                    + RepositoryGenerator.closest(c, known) + ". Use the record's component names: " + String.join(", ", known)
                    + ".");
                return null;
            }
            if (components.contains(c)) {
                fail.accept(element, label + " names " + c + " twice. Name each component once.");
                return null;
            }
            components.add(c);
            cols.add(columns.get(c).toLowerCase(Locale.ROOT));
            descending.add(m.group(2) != null && m.group(2).equalsIgnoreCase("desc"));
        }
        if (method.equals("hash") && cols.size() > 1) {
            fail.accept(element, label + " uses HASH, which covers one column, but it names " + cols.size() + ". Leave out"
                + " using to get BTREE, which covers several.");
            return null;
        }
        if (unique && !method.equals("btree")) {
            fail.accept(element, label + " is unique and uses " + method.toUpperCase(Locale.ROOT) + ", but Postgres makes"
                + " unique indexes only with BTREE. Leave out using, or make it a plain @Index.");
            return null;
        }
        if (!method.equals("btree") && descending.contains(true)) {
            fail.accept(element, label + " sorts " + components.get(descending.indexOf(true)) + " desc, but only BTREE"
                + " indexes keep an order. Remove desc, or leave out using to get BTREE.");
            return null;
        }
        if (!name.isEmpty() && !name.matches("[a-z_][a-z0-9_$]*")) {
            fail.accept(element, label + " is named \"" + name + "\", which Postgres would fold or reject. Use lower-case"
                + " letters, digits and underscores, such as \"users_email_key\".");
            return null;
        }
        if (name.length() > MAX_NAME) {
            fail.accept(element, label + " is named " + name + ", longer than Postgres's " + MAX_NAME + " characters, so"
                + " Postgres would shorten it. Give it a shorter name.");
            return null;
        }
        if (name.isEmpty()) {
            String base = table.contains(".") ? table.substring(table.indexOf('.') + 1) : table;
            name = base.toLowerCase(Locale.ROOT) + "_" + String.join("_", cols) + (unique ? "_key" : "_idx");
            if (name.length() > MAX_NAME) {
                fail.accept(element, label + " would be named " + name + ", longer than Postgres's " + MAX_NAME + " characters,"
                    + " so Postgres would shorten it. Name it: " + annotation + "(" + (component == null ? "value = {...}, " : "")
                    + "name = \"...\").");
                return null;
            }
        }
        return new Declared(name, components, cols, descending, unique, method, where, element, label, message);
    }
}
