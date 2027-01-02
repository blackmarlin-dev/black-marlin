package dev.blackmarlin.processor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.stream.Stream;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.Diagnostic;

/**
 * Checks {@code @Table} records against {@code db/schema.json}, the schema {@code marlin db sync}
 * read from a database with every migration applied. The build passes the file with
 * {@code -Amarlin.schema} and the migrations folder with {@code -Amarlin.migrations}; without
 * them nothing is checked. A snapshot older than the migrations fails the build, so the checks
 * never run against a schema that no longer exists.
 */
final class SchemaCheck {

    static final String SCHEMA_OPTION = "marlin.schema";
    static final String MIGRATIONS_OPTION = "marlin.migrations";
    /** Set by {@code marlin db sync}: write the queries to this file and check nothing. */
    static final String SYNC_OPTION = "marlin.sync";
    /** Set by {@code marlin g migration}: write SQL that fixes what the checks find to this file, instead of failing. */
    static final String DRAFT_OPTION = "marlin.draft";
    private static final String SYNC = "Run `marlin db sync`, then commit db/schema.json.";

    /** One record component as the repository maps it. */
    record Mapped(String component, String column, TypeMirror type, boolean json, boolean id, boolean version,
                  Element element, boolean encrypted) {

        Mapped(String component, String column, TypeMirror type, boolean json, boolean id, boolean version,
               Element element) {
            this(component, column, type, json, id, version, element, false);
        }
    }

    /** A bound parameter: its name in the SQL and the type Postgres sees for it. */
    record Param(String name, String type, boolean nullable) {
    }

    /** A column the result mapping reads: by label, or the first column when {@code label} is null. */
    record Expected(String where, String label, TypeMirror type, boolean json) {
    }

    /** One @Query as the generated code runs it. {@code key} is the repository, method and parameter types. */
    record Query(String key, String method, String sql, List<Param> params, List<Expected> expected) {
    }

    /**
     * @param comment  the column's comment, or null
     * @param detailed whether the snapshot records sizes and comments ({@code marlin db sync} since ADR 0083)
     */
    private record Column(String name, String type, boolean isEnum, boolean nullable, boolean hasDefault,
                          boolean identity, boolean generated, String defaultValue, String comment, boolean detailed) {
    }

    /** A single-column foreign key: {@code column} of the owning table references {@code references} of {@code target}. */
    record Link(String name, String column, String target, String references) {
    }

    /** An index from the snapshot: its key columns (or expressions), order, method and predicate. */
    private record Idx(String name, List<String> columns, List<Boolean> descending, boolean unique, String method,
                       String where) {

        String definition() {
            List<String> out = new ArrayList<>();
            for (int i = 0; i < columns.size(); i++) {
                out.add(columns.get(i) + (i < descending.size() && descending.get(i) ? " desc" : ""));
            }
            return (method.equals("btree") ? "" : "using " + method + " ") + "(" + String.join(", ", out) + ")"
                + (where == null || where.isEmpty() ? "" : " where " + where);
        }
    }

    /** @param indexes the indexes other than the primary key; null in a snapshot written before they were recorded */
    private record Table(String schema, String name, Map<String, Column> columns, List<String> primaryKey,
                         List<List<String>> unique, List<Link> links, List<Idx> indexes) {

        String qualified() {
            return schema.equals("public") ? name : schema + "." + name;
        }
    }

    private final ProcessingEnvironment env;
    /** Why there are no tables: an error was already reported, or {@code marlin db sync} is compiling. */
    private boolean quiet;
    /** Tables by {@code schema.name}; null when there is nothing to check against. */
    private Map<String, Table> tables;
    /** The snapshot's query descriptions by key. */
    private Map<String, Map<?, ?>> described = Map.of();
    /** The Postgres version and migration files the snapshot was written from, for the Dev UI. */
    private String postgres;
    private List<String> migrationFiles = List.of();
    /** In a draft build, the SQL drafted per table; null otherwise. */
    private Map<String, List<String>> draft;

    private SchemaCheck(ProcessingEnvironment env) {
        this.env = env;
    }

    /** Reads the snapshot named by the build options and reports a stale or broken one. */
    static SchemaCheck load(ProcessingEnvironment env) {
        SchemaCheck check = new SchemaCheck(env);
        if (env.getOptions().get(SYNC_OPTION) != null) {
            check.quiet = true;
            return check;
        }
        String schema = env.getOptions().get(SCHEMA_OPTION);
        if (schema == null || schema.isBlank()) {
            return check;
        }
        Path file = Path.of(schema);
        if (!Files.isRegularFile(file)) {
            env.getMessager().printMessage(Diagnostic.Kind.WARNING, file + " doesn't exist, so the build can't check @Table"
                + " records against the database. Run `marlin db sync` to write it.");
            return check;
        }
        Object parsed;
        try {
            parsed = new JsonReader(Files.readString(file)).read();
        } catch (IOException | IllegalArgumentException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, file + " can't be read (" + e.getMessage() + "). " + SYNC);
            check.quiet = true;
            return check;
        }
        if (!(parsed instanceof Map<?, ?> root) || !Double.valueOf(1).equals(root.get("version"))) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, file + " isn't a schema this processor reads. " + SYNC);
            check.quiet = true;
            return check;
        }
        String migrations = env.getOptions().get(MIGRATIONS_OPTION);
        if (migrations != null && !migrations.isBlank()) {
            String stale = stale(root.get("migrations"), Path.of(migrations));
            if (stale != null) {
                env.getMessager().printMessage(Diagnostic.Kind.ERROR, "db/schema.json is out of date: " + stale + ". " + SYNC);
                check.quiet = true;
                return check;
            }
        }
        check.tables = tables(root.get("tables"));
        check.postgres = root.get("postgres") instanceof String v ? v : null;
        if (root.get("migrations") instanceof List<?> files) {
            check.migrationFiles = files.stream().<String>mapMulti((f, out) -> {
                if (f instanceof Map<?, ?> m && m.get("file") instanceof String name) {
                    out.accept(name);
                }
            }).sorted().toList();
        }
        Map<String, Map<?, ?>> queries = new LinkedHashMap<>();
        if (root.get("queries") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> q && q.get("key") instanceof String key) {
                    queries.put(key, q);
                }
            }
        }
        check.described = queries;
        if (env.getOptions().get(DRAFT_OPTION) != null) {
            check.draft = new TreeMap<>();
        }
        return check;
    }

    /** Whether this build drafts a migration rather than failing on what a migration fixes. */
    boolean drafting() {
        return draft != null;
    }

    private void draft(String table, String sql) {
        draft.computeIfAbsent(table, t -> new ArrayList<>()).add(sql);
    }

    /** Foreign keys result shapes need, written after every table exists. */
    private final java.util.Set<String> draftedKeys = new java.util.LinkedHashSet<>();

    /**
     * Drafts the foreign key a result shape follows: {@code owner.column} references
     * {@code table.references}, with an index when rows are looked up by it.
     */
    void draftForeignKey(String where, String owner, String column, String table, String references, boolean index) {
        draftedKeys.add("-- " + where + " follows " + owner + "." + column + ".\nalter table " + owner + " add foreign key ("
            + column + ") references " + table + " (" + references + ");" + (index ? "\ncreate index on " + owner + " ("
            + column + ");" : ""));
    }

    boolean active() {
        return tables != null;
    }

    /**
     * Whether a missing schema needs no message: the snapshot's own error was reported, or
     * {@code marlin db sync} is compiling to collect queries.
     */
    boolean quiet() {
        return quiet;
    }

    /** Postgres's name for an unquoted table name: lower case, with {@code public.} when no schema is given. */
    private static String key(String tableName) {
        String folded = tableName.toLowerCase(Locale.ROOT);
        return folded.contains(".") ? folded : "public." + folded;
    }

    /**
     * The single-column foreign keys from {@code from} to {@code to}, or null without a snapshot.
     * Composite keys are left out: a relation matches one column.
     */
    List<Link> links(String from, String to) {
        if (tables == null) {
            return null;
        }
        Table table = tables.get(key(from));
        if (table == null) {
            return List.of();
        }
        return table.links().stream().filter(l -> l.target().equals(key(to))).toList();
    }

    /** Whether the snapshot has {@code tableName}; null without a snapshot, or while drafting a migration. */
    Boolean hasTable(String tableName) {
        return tables == null || draft != null ? null : tables.containsKey(key(tableName));
    }

    /** Whether {@code column} alone is unique in {@code table} (its primary key or a unique index); null without a snapshot. */
    Boolean unique(String tableName, String column) {
        if (tables == null) {
            return null;
        }
        Table table = tables.get(key(tableName));
        String c = column.toLowerCase(Locale.ROOT);
        return table != null && (table.primaryKey().equals(List.of(c)) || table.unique().contains(List.of(c)));
    }

    // ------------------------------------------------------------------ for the Dev UI

    /** What the build checked the entities against: the snapshot's Postgres and migrations; null without one. */
    record Summary(String postgres, List<String> migrations, List<String> tables) {
    }

    /** One column as the snapshot records it. */
    record ColumnView(String name, String type, boolean nullable, String defaultValue, boolean identity, boolean generated) {
    }

    /** A single-column foreign key between two tables, by their qualified names. */
    record LinkView(String table, String column, String target, String references) {
    }

    /** An index other than the primary key, as {@code create index} would write it after the table. */
    record IndexView(String name, String definition, boolean unique) {
    }

    /** A table in the snapshot: its columns, primary key, foreign keys out and in, and indexes (null for an old snapshot). */
    record TableView(String name, List<ColumnView> columns, List<String> primaryKey, List<LinkView> out, List<LinkView> in,
                     List<IndexView> indexes) {
    }

    Summary summary() {
        if (tables == null) {
            return null;
        }
        return new Summary(postgres, migrationFiles, tables.values().stream().map(Table::qualified).toList());
    }

    /** The snapshot's view of {@code tableName}, or null without a snapshot or when it has no such table. */
    TableView describe(String tableName) {
        Table table = tables == null ? null : tables.get(key(tableName));
        if (table == null) {
            return null;
        }
        List<ColumnView> columns = table.columns().values().stream()
            .map(c -> new ColumnView(c.name(), c.type(), c.nullable(), c.defaultValue(), c.identity(), c.generated())).toList();
        List<LinkView> out = table.links().stream()
            .map(l -> new LinkView(table.qualified(), l.column(), qualified(l.target()), l.references())).toList();
        List<LinkView> in = new ArrayList<>();
        String self = table.schema() + "." + table.name();
        for (Table other : tables.values()) {
            for (Link l : other.links()) {
                if (l.target().equals(self)) {
                    in.add(new LinkView(other.qualified(), l.column(), table.qualified(), l.references()));
                }
            }
        }
        List<IndexView> indexes = table.indexes() == null ? null
            : table.indexes().stream().map(i -> new IndexView(i.name(), i.definition(), i.unique())).toList();
        return new TableView(table.qualified(), columns, table.primaryKey(), out, in, indexes);
    }

    /** {@code public.orders} as {@code orders}; other schemas keep theirs. */
    private static String qualified(String key) {
        return key.startsWith("public.") ? key.substring("public.".length()) : key;
    }

    // ------------------------------------------------------------------ staleness

    /** What changed between the snapshot's migrations and the folder, or null when nothing did. */
    private static String stale(Object recorded, Path folder) {
        Map<String, String> before = new TreeMap<>();
        if (recorded instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && m.get("file") instanceof String f && m.get("sha256") instanceof String h) {
                    before.put(f, h);
                }
            }
        }
        Map<String, String> now = new TreeMap<>();
        if (Files.isDirectory(folder)) {
            try (Stream<Path> files = Files.list(folder)) {
                for (Path path : files.filter(Files::isRegularFile).toList()) {
                    String name = path.getFileName().toString();
                    if (name.matches("(V[0-9][0-9._]*__.+|R__.+)\\.sql")) {
                        now.put(name, sha256(path));
                    }
                }
            } catch (IOException e) {
                return "the migrations in " + folder + " can't be read (" + e.getMessage() + ")";
            }
        }
        List<String> changes = new ArrayList<>();
        now.forEach((file, hash) -> {
            if (!before.containsKey(file)) {
                changes.add(file + " is new");
            } else if (!before.get(file).equals(hash)) {
                changes.add(file + " changed");
            }
        });
        before.keySet().stream().filter(f -> !now.containsKey(f)).forEach(f -> changes.add(f + " was removed"));
        return changes.isEmpty() ? null : String.join(", ", changes);
    }

    private static String sha256(Path file) throws IOException {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK has SHA-256", e);
        }
    }

    private static Map<String, Table> tables(Object value) {
        Map<String, Table> tables = new LinkedHashMap<>();
        if (!(value instanceof List<?> list)) {
            return tables;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> t)) {
                continue;
            }
            Map<String, Column> columns = new LinkedHashMap<>();
            if (t.get("columns") instanceof List<?> cs) {
                for (Object c : cs) {
                    if (c instanceof Map<?, ?> m) {
                        String name = (String) m.get("name");
                        columns.put(name, new Column(name, (String) m.get("type"), Boolean.TRUE.equals(m.get("enum")),
                            !Boolean.FALSE.equals(m.get("nullable")), m.get("default") != null,
                            Boolean.TRUE.equals(m.get("identity")), Boolean.TRUE.equals(m.get("generated")),
                            m.get("default") instanceof String d ? d : null, m.get("comment") instanceof String k ? k : null,
                            m.containsKey("comment")));
                    }
                }
            }
            List<String> key = new ArrayList<>();
            if (t.get("primaryKey") instanceof List<?> pk) {
                pk.forEach(k -> key.add((String) k));
            }
            List<List<String>> unique = new ArrayList<>();
            if (t.get("unique") instanceof List<?> us) {
                for (Object u : us) {
                    if (u instanceof List<?> cols) {
                        unique.add(cols.stream().map(String::valueOf).toList());
                    }
                }
            }
            List<Link> links = new ArrayList<>();
            if (t.get("foreignKeys") instanceof List<?> fks) {
                for (Object f : fks) {
                    if (f instanceof Map<?, ?> fk && fk.get("columns") instanceof List<?> from && from.size() == 1
                        && fk.get("references") instanceof List<?> to && to.size() == 1) {
                        links.add(new Link(String.valueOf(fk.get("name")), String.valueOf(from.getFirst()),
                            String.valueOf(fk.get("table")), String.valueOf(to.getFirst())));
                    }
                }
            }
            List<Idx> indexes = null;
            if (t.get("indexes") instanceof List<?> is) {
                indexes = new ArrayList<>();
                for (Object i : is) {
                    if (i instanceof Map<?, ?> m && m.get("columns") instanceof List<?> cs) {
                        List<Boolean> desc = new ArrayList<>();
                        if (m.get("descending") instanceof List<?> ds) {
                            ds.forEach(d -> desc.add(Boolean.TRUE.equals(d)));
                        }
                        indexes.add(new Idx(String.valueOf(m.get("name")), cs.stream().map(String::valueOf).toList(), desc,
                            Boolean.TRUE.equals(m.get("unique")), String.valueOf(m.get("method")),
                            m.get("where") instanceof String w ? w : ""));
                    }
                }
            }
            Table table = new Table((String) t.get("schema"), (String) t.get("name"), columns, key, unique, links, indexes);
            tables.put(table.schema() + "." + table.name(), table);
        }
        return tables;
    }

    // ------------------------------------------------------------------ the entity checks

    /**
     * Checks one entity's table and columns.
     *
     * @param generatedId whether a null id means the database generates it
     * @return false after reporting errors through {@code fail}
     */
    boolean check(TypeElement type, String tableName, List<Mapped> mapped, boolean generatedId,
                  BiConsumer<Element, String> fail) {
        if (tables == null) {
            return true;
        }
        String simple = type.getSimpleName().toString();
        // Unquoted identifiers fold to lower case in Postgres, and the generated SQL doesn't quote.
        String folded = tableName.toLowerCase(Locale.ROOT);
        Table table = tables.get(key(tableName));
        if (table == null && draft != null) {
            draft(folded, createTable(type, folded, mapped, generatedId));
            return true;
        }
        if (table == null) {
            fail.accept(type, simple + " is @Table(\"" + tableName + "\"), but db/schema.json has no table " + folded + "."
                + closest(folded, tables.values().stream().map(Table::qualified).toList())
                + " Fix the name, or add a migration that creates it and run `marlin db sync`.");
            return false;
        }
        boolean ok = true;
        Set<String> mappedColumns = new java.util.HashSet<>();
        for (Mapped m : mapped) {
            String columnName = m.column().toLowerCase(Locale.ROOT);
            mappedColumns.add(columnName);
            String where = simple + "." + m.component();
            Column column = table.columns().get(columnName);
            if (column == null && draft != null) {
                draft(table.qualified(), addColumn(table.qualified(), where, m, columnName));
                continue;
            }
            if (column == null) {
                fail.accept(m.element(), where + " maps to column " + columnName + ", which " + table.qualified()
                    + " doesn't have." + closest(columnName, List.copyOf(table.columns().keySet()))
                    + " Name the column with @Column(\"...\"), or add it in a new migration and run `marlin db sync`.");
                ok = false;
                continue;
            }
            String place = table.qualified() + "." + column.name();
            ColumnRules rules = m.component().endsWith("(blind index)") ? ColumnRules.NONE : ColumnRules.of(env, m.element());
            if (column.generated() && !rules.readOnly()) {
                fail.accept(m.element(), place + " is a generated column, so inserts and updates can't write it, and "
                    + where + " would write it. Remove " + m.component() + " from " + simple + ", or mark it"
                    + " @Column(insertable = false, updatable = false) to read it.");
                ok = false;
                continue;
            }
            if (column.isEnum() && draft != null) {
                String check = enumCheck(m, column.name());
                draft(table.qualified(), "-- " + where + ": marlin-data stores enums as text.\nalter table " + table.qualified()
                    + " alter column " + column.name() + " type text using " + column.name() + "::text;"
                    + (check.isEmpty() ? "" : "\nalter table " + table.qualified() + " add" + check + ";"));
                continue;
            }
            if (column.isEnum()) {
                fail.accept(m.element(), place + " is the Postgres enum " + column.type() + ". marlin-data stores enums as"
                    + " text, so writing " + where + " would fail. In a new migration, change the column to text with a"
                    + " check constraint listing the values.");
                ok = false;
                continue;
            }
            String base = base(column.type());
            List<String> accepted = accepted(m.type(), m.json());
            if (!accepted.contains(base) && draft != null && !accepted.isEmpty()) {
                String to = accepted.getFirst();
                draft(table.qualified(), "-- " + where + " is " + describe(m) + "; the column was " + column.type()
                    + ". Values that don't convert make this fail.\nalter table " + table.qualified() + " alter column "
                    + column.name() + " type " + to + " using " + column.name() + "::" + to + ";");
                continue;
            }
            Optional<StoredEnums.Info> stored = StoredEnums.info(env, m.type());
            if (!accepted.contains(base) && stored.isPresent()) {
                StoredEnums.Info info = stored.get();
                String name = info.type().getSimpleName().toString();
                fail.accept(m.element(), info.numeric()
                    ? where + " is a " + name + ", whose @Stored values are numbers (" + String.join(", ", info.codes()) + "), but "
                        + place + " is " + column.type() + ". Change the column to smallint in a new migration, or store text"
                        + " values such as @Stored(\"P\")."
                    : where + " is a " + name + ", whose @Stored values are text (" + String.join(", ", info.literals()) + "), but "
                        + place + " is " + column.type() + ". Store numbers, such as @Stored(\"1\"), or change the column to"
                        + " text in a new migration.");
                ok = false;
                continue;
            }
            if (!accepted.contains(base) && m.encrypted()) {
                fail.accept(m.element(), where + " is stored encrypted, as bytea, but " + place + " is " + column.type()
                    + ". Change the column to bytea in a new migration (`marlin g migration` drafts it), or remove @Encrypt.");
                ok = false;
                continue;
            }
            if (!accepted.contains(base)) {
                fail.accept(m.element(), where + " (" + describe(m) + ") maps to " + place + ", which is " + column.type() + ". "
                    + suggestion(base) + ", or change the column to " + accepted.getFirst() + " in a new migration.");
                ok = false;
                continue;
            }
            if (column.nullable() && m.type().getKind().isPrimitive() && draft != null) {
                draft(table.qualified(), "-- " + where + " is a " + m.type() + ", which can't hold null. This fails while a row"
                    + " has null in " + column.name() + ": update those rows first.\nalter table " + table.qualified()
                    + " alter column " + column.name() + " set not null;");
            } else if (column.nullable() && m.type().getKind().isPrimitive()) {
                fail.accept(m.element(), where + " (" + m.type() + ") maps to " + place + ", which allows null, and "
                    + m.type() + " can't hold null. " + (m.version()
                        ? "A @Version column must be NOT NULL: add NOT NULL DEFAULT 0 in a new migration."
                        : "Use " + boxed(m.type()) + ", or add NOT NULL to the column in a new migration."));
                ok = false;
            }
            ok &= checkRules(table, column, place, where, m, rules, fail);
            ok &= checkMoneyScale(table, column, place, where, m, fail);
            if (has(m.element(), "DeletedAt") && !column.nullable() && draft != null) {
                draft(table.qualified(), "-- " + where + " is @DeletedAt: live rows hold null.\nalter table " + table.qualified()
                    + " alter column " + column.name() + " drop not null;");
            } else if (has(m.element(), "DeletedAt") && !column.nullable()) {
                fail.accept(m.element(), where + " is @DeletedAt, so live rows hold null, but " + place + " is NOT NULL. Run"
                    + " `marlin g migration` to draft `alter table " + table.qualified() + " alter column " + column.name()
                    + " drop not null`, or write it in a new migration.");
                ok = false;
            }
            if (m.id()) {
                if (!table.primaryKey().equals(List.of(column.name()))) {
                    fail.accept(m.element(), where + " is the @Id, but " + (table.primaryKey().isEmpty()
                        ? table.qualified() + " has no primary key. Add PRIMARY KEY (" + column.name() + ")"
                        : "the primary key of " + table.qualified() + " is (" + String.join(", ", table.primaryKey())
                            + "). marlin-data needs a single-column primary key on the @Id: make it PRIMARY KEY ("
                            + column.name() + ")") + " in a new migration.");
                    ok = false;
                }
                if (generatedId && !column.hasDefault() && !column.identity() && draft != null) {
                    String t = table.qualified();
                    draft(t, "-- " + where + " is null for new rows, so the database numbers them, starting after the"
                        + " highest id.\nalter table " + t + " alter column " + column.name() + " add generated by default as"
                        + " identity;\nselect setval(pg_get_serial_sequence('" + t + "', '" + column.name() + "'), coalesce(max("
                        + column.name() + "), 0) + 1, false) from " + t + ";");
                } else if (generatedId && !column.hasDefault() && !column.identity()) {
                    fail.accept(m.element(), where + " (" + MarlinProcessor.simple(m.type().toString())
                        + ") is the @Id, so a null id means the database generates it, but " + place + " has no default or identity."
                        + " Declare it `" + base + " generated by default as identity` in a new migration, or set the id"
                        + " yourself and make it a primitive.");
                    ok = false;
                }
            }
        }
        for (Column column : table.columns().values()) {
            if (!column.nullable() && !column.hasDefault() && !column.identity() && !column.generated()
                && !mappedColumns.contains(column.name()) && draft != null) {
                draft(table.qualified(), "-- " + simple + " has no component for " + column.name() + ", so inserts leave it"
                    + " empty. Or drop it: alter table " + table.qualified() + " drop column " + column.name() + ";\nalter table "
                    + table.qualified() + " alter column " + column.name() + " drop not null;");
            } else if (!column.nullable() && !column.hasDefault() && !column.identity() && !column.generated()
                && !mappedColumns.contains(column.name())) {
                fail.accept(type, table.qualified() + "." + column.name() + " is NOT NULL with no default, but " + simple
                    + " has no component for it, so every insert would fail. Add `" + suggestedType(base(column.type())) + " "
                    + camel(column.name()) + "` to " + simple + ", or give the column a default in a new migration.");
                ok = false;
            }
        }
        return ok;
    }

    // ------------------------------------------------------------------ @Column rules (ADR 0083)

    /** Whether the build already said the snapshot predates column sizes and comments. */
    private boolean saidNoDetails;

    /** Checks what {@code @Column} says against the column, or drafts the change. */
    private boolean checkRules(Table table, Column column, String place, String where, Mapped m, ColumnRules rules,
                               BiConsumer<Element, String> fail) {
        if (rules == ColumnRules.NONE) {
            return true;
        }
        boolean ok = true;
        String t = table.qualified();
        String change = " Change the column in a new migration (`marlin g migration` drafts it), or change the attribute.";
        if (rules.nullable() && !column.nullable()) {
            if (draft != null) {
                draft(t, "-- " + where + " is @Column(nullable = true).\nalter table " + t + " alter column " + column.name()
                    + " drop not null;");
            } else {
                fail.accept(m.element(), place + " is NOT NULL, but " + where + " has @Column(nullable = true)." + change);
                ok = false;
            }
        }
        if (!rules.insertable() && !column.nullable() && !column.hasDefault() && !column.identity() && !column.generated()) {
            String problem = place + " is NOT NULL with no default, but " + where + " has @Column(insertable = false), so"
                + " inserts leave it out and would fail. Give the column a default in a new migration, or remove insertable"
                + " = false.";
            if (draft != null) {
                draft(t, "-- " + problem.replace("\n", " ") + "\n-- alter table " + t + " alter column " + column.name()
                    + " set default ...;");
            } else {
                fail.accept(m.element(), problem);
                ok = false;
            }
        }
        boolean sized = rules.length() > 0 || rules.precision() > 0 || !rules.definition().isEmpty() || !rules.comment().isEmpty();
        if (sized && !column.detailed()) {
            if (!saidNoDetails) {
                saidNoDetails = true;
                env.getMessager().printMessage(Diagnostic.Kind.WARNING, "db/schema.json was written before marlin db sync"
                    + " recorded column sizes and comments, so @Column's length, precision, scale, columnDefinition and"
                    + " comment aren't checked against it yet. Run `marlin db sync` again.");
            }
            return ok;
        }
        String base = base(column.type());
        java.util.regex.Matcher modifier = java.util.regex.Pattern.compile("\\((\\d+)(?:,(\\d+))?\\)").matcher(column.type());
        boolean modified = modifier.find();
        if (rules.length() > 0 && (base.equals("character varying") || base.equals("character")) && modified
            && Integer.parseInt(modifier.group(1)) < rules.length()) {
            if (draft != null) {
                draft(t, "-- " + where + " is @Column(length = " + rules.length() + ").\nalter table " + t + " alter column "
                    + column.name() + " type character varying(" + rules.length() + ");");
            } else {
                fail.accept(m.element(), place + " is " + column.type() + ", but " + where + " has @Column(length = "
                    + rules.length() + ")." + change);
                ok = false;
            }
        }
        if (rules.precision() > 0 && base.equals("numeric") && modified) {
            int p = Integer.parseInt(modifier.group(1));
            int s = modifier.group(2) == null ? 0 : Integer.parseInt(modifier.group(2));
            if (s != rules.scale() || p - s < rules.precision() - rules.scale()) {
                if (draft != null) {
                    draft(t, "-- " + where + " is " + rules.numeric() + ".\nalter table " + t + " alter column " + column.name()
                        + " type numeric(" + rules.precision() + "," + rules.scale() + ");");
                } else {
                    fail.accept(m.element(), place + " is " + column.type() + ", but " + where + " has " + rules.numeric() + "."
                        + change);
                    ok = false;
                }
            }
        }
        if (!rules.definition().isEmpty()) {
            String defined = ColumnRules.definedType(rules.definition());
            if (!defined.equals(ColumnRules.normalize(column.type()))) {
                if (draft != null) {
                    draft(t, "-- " + where + " has @Column(columnDefinition = " + MarlinProcessor.q(rules.definition())
                        + ").\nalter table " + t + " alter column " + column.name() + " type " + defined + ";");
                } else {
                    fail.accept(m.element(), place + " is " + column.type() + ", but " + where + "'s columnDefinition starts"
                        + " with " + defined + "." + change);
                    ok = false;
                }
            }
        }
        if (!rules.comment().isEmpty() && !rules.comment().equals(column.comment())) {
            if (draft != null) {
                draft(t, "comment on column " + t + "." + column.name() + " is " + literal(rules.comment()) + ";");
            } else {
                env.getMessager().printMessage(Diagnostic.Kind.WARNING, place + "'s comment is "
                    + (column.comment() == null ? "empty" : MarlinProcessor.q(column.comment())) + ", but " + where
                    + " says " + MarlinProcessor.q(rules.comment()) + ". Run `marlin g migration` to draft"
                    + " `comment on column`, or change the attribute.", m.element());
            }
        }
        return ok;
    }

    /** A SQL string literal. */
    private static String literal(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    // ------------------------------------------------------------------ @Index and @Unique

    /** Whether the build already said the snapshot predates index checks. */
    private boolean saidNoIndexes;
    /** In a draft build, per table, the indexes no record declares, for {@code --list-undeclared}. */
    private final Map<String, List<String>> undeclared = new TreeMap<>();

    /**
     * Checks the indexes {@code type} declares against its table, or drafts the missing ones.
     *
     * @return the name each declared index has in the database (another name when the table has
     *         the same index under it), or null after reporting errors through {@code fail}
     */
    Map<String, String> checkIndexes(TypeElement type, String tableName, List<Indexes.Declared> declared,
                                     BiConsumer<Element, String> fail) {
        Map<String, String> names = new LinkedHashMap<>();
        if (tables == null) {
            return names;
        }
        Table table = tables.get(key(tableName));
        if (table == null) {
            if (draft != null) {
                String folded = tableName.toLowerCase(Locale.ROOT);
                declared.forEach(d -> draft(folded, "-- " + d.label() + "\n" + d.create(folded)));
            }
            return names;
        }
        if (table.indexes() == null) {
            if (!declared.isEmpty() && !saidNoIndexes) {
                saidNoIndexes = true;
                env.getMessager().printMessage(Diagnostic.Kind.WARNING, "db/schema.json was written before marlin db sync"
                    + " recorded indexes, so @Index and @Unique aren't checked against it yet. Run `marlin db sync` again.");
            }
            return names;
        }
        boolean ok = true;
        java.util.Set<String> matched = new java.util.HashSet<>();
        for (Indexes.Declared d : declared) {
            Idx named = table.indexes().stream().filter(i -> i.name().equalsIgnoreCase(d.name())).findFirst().orElse(null);
            Idx found = named != null && same(d, named) ? named
                : named == null ? table.indexes().stream().filter(i -> same(d, i)).findFirst().orElse(null) : null;
            if (found != null) {
                names.put(d.name(), found.name());
                matched.add(found.name());
                continue;
            }
            String kind = d.unique() ? "the unique index " : "the index ";
            if (draft != null) {
                String note = "-- " + d.label() + ". On a large table, use `create index concurrently` in a migration of its own.\n";
                draft(table.qualified(), note + (named == null ? "" : "drop index " + (table.schema().equals("public") ? ""
                    : table.schema() + ".") + named.name() + ";\n") + d.create(table.qualified()));
                matched.add(d.name());
                continue;
            }
            if (named == null) {
                fail.accept(d.element(), table.qualified() + " needs " + kind + d.definition() + " for " + d.label() + "."
                    + " Run `marlin g migration` to draft it, or remove " + (d.label().startsWith("@Column(unique = true)")
                    ? "unique = true" : "the " + d.label().substring(0, d.label().indexOf(' '))) + ".");
            } else {
                fail.accept(d.element(), table.qualified() + " has an index named " + named.name() + ", but it's "
                    + (named.unique() ? "unique " : "") + named.definition() + ", and " + d.label() + " declares "
                    + (d.unique() ? "unique " : "") + d.definition() + ". Run `marlin g migration` to draft the change, or"
                    + " declare it as Postgres has it (predicates as Postgres prints them).");
            }
            ok = false;
        }
        if (draft != null) {
            List<String> rest = table.indexes().stream().filter(i -> !matched.contains(i.name()))
                .map(i -> i.name() + " " + (i.unique() ? "unique " : "") + i.definition()).toList();
            if (!rest.isEmpty()) {
                undeclared.put(table.qualified(), rest);
            }
        }
        return ok ? names : null;
    }

    /** Whether a declared index is the snapshot's: columns, order, uniqueness, method and predicate. */
    private static boolean same(Indexes.Declared d, Idx i) {
        List<Boolean> desc = new ArrayList<>(i.descending());
        while (desc.size() < i.columns().size()) {
            desc.add(false);
        }
        return d.unique() == i.unique() && d.method().equalsIgnoreCase(i.method())
            && d.columns().equals(i.columns().stream().map(c -> c.toLowerCase(Locale.ROOT)).toList())
            && d.descending().equals(desc) && predicate(d.where()).equals(predicate(i.where()));
    }

    /** A predicate compared as Postgres prints it, ignoring case, spaces and brackets. */
    private static String predicate(String sql) {
        return sql == null ? "" : sql.toLowerCase(Locale.ROOT).replaceAll("[\\s()]", "");
    }

    // ------------------------------------------------------------------ @Query

    /**
     * Checks one @Query against the description Postgres gave during {@code marlin db sync}.
     *
     * @return false after reporting errors through {@code fail}
     */
    boolean checkQuery(Element method, Query query, BiConsumer<Element, String> fail) {
        if (tables == null || draft != null) {
            return true;
        }
        String on = "The @Query on " + query.method();
        Map<?, ?> d = described.get(query.key());
        if (d == null) {
            // Same method, other parameter types: it changed rather than appeared.
            String prefix = query.key().substring(0, query.key().indexOf('(') + 1);
            boolean renamed = described.keySet().stream().anyMatch(k -> k.startsWith(prefix));
            fail.accept(method, on + (renamed ? " changed since the last `marlin db sync`" : " isn't in db/schema.json yet")
                + ", so its SQL hasn't been checked. " + SYNC);
            return false;
        }
        List<String> types = new ArrayList<>();
        if (d.get("params") instanceof List<?> ps) {
            ps.forEach(p -> types.add(p instanceof Map<?, ?> m ? String.valueOf(m.get("type")) : ""));
        }
        if (!query.sql().equals(d.get("sql")) || !types.equals(query.params().stream().map(Param::type).toList())) {
            fail.accept(method, on + " changed since the last `marlin db sync`, so its SQL hasn't been checked. " + SYNC);
            return false;
        }
        if (d.get("error") instanceof Map<?, ?> error) {
            String sent = query.params().isEmpty() ? "" : " Parameters are sent as " + String.join(", ", query.params().stream()
                .map(p -> ":" + p.name() + " " + p.type()).toList()) + ".";
            fail.accept(method, on + " fails in Postgres: " + message(error) + sent + (query.params().isEmpty()
                ? " Fix the SQL" : " Fix the SQL, or give a parameter the Java type of what it's compared with")
                + ", then run `marlin db sync`.");
            return false;
        }
        if (d.get("nullError") instanceof Map<?, ?> error) {
            Param param = numbered(error, query.params());
            String which = param == null ? "a parameter is null" : ":" + param.name() + " is null";
            String cast = param == null ? "" : " such as :" + param.name() + "::" + shortType(param.type()) + ",";
            fail.accept(method, on + " works while every parameter has a value, but fails when " + which + ": "
                + message(error) + " A null is sent without a type, so Postgres needs one from the SQL. Cast the parameter,"
                + cast + " then run `marlin db sync`.");
            return false;
        }
        if (query.expected().isEmpty()) {
            return true;
        }
        Map<String, String> columns = new LinkedHashMap<>();
        if (d.get("columns") instanceof List<?> cs) {
            for (Object c : cs) {
                if (c instanceof Map<?, ?> m) {
                    columns.putIfAbsent(String.valueOf(m.get("name")), base(String.valueOf(m.get("type"))));
                }
            }
        }
        if (columns.isEmpty()) {
            fail.accept(method, on + " returns no columns. Select the columns to read, or add RETURNING.");
            return false;
        }
        boolean ok = true;
        for (Expected e : query.expected()) {
            String label = e.label() == null ? columns.keySet().iterator().next() : e.label().toLowerCase(Locale.ROOT);
            String type = columns.get(label);
            String javaType = (e.json() ? "@Json " : "") + MarlinProcessor.simple(e.type().toString());
            if (type == null) {
                fail.accept(method, e.where() + " reads column " + label + ", but the SQL of " + query.method() + " returns "
                    + String.join(", ", columns.keySet()) + "." + closest(label, List.copyOf(columns.keySet()))
                    + " Name a column `as " + label + "`, or put @Column(\"...\") on the component.");
                ok = false;
                continue;
            }
            List<String> accepted = accepted(e.type(), e.json());
            if (!accepted.contains(type)) {
                fail.accept(method, e.where() + " (" + javaType + ") reads column " + label + ", which the SQL of "
                    + query.method() + " returns as " + type + ". " + suggestion(type) + ", or cast the column in the SQL ("
                    + label + "::" + shortType(accepted.isEmpty() ? type : accepted.getFirst()) + ").");
                ok = false;
            }
        }
        return ok;
    }

    private static String message(Map<?, ?> error) {
        String text = String.valueOf(error.get("message"));
        Object hint = error.get("hint");
        text = text.endsWith(".") ? text : text + ".";
        return hint == null ? text : text + " Postgres: " + hint;
    }

    /** The parameter a Postgres message names as {@code $n}. */
    private static Param numbered(Map<?, ?> error, List<Param> params) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\$(\\d+)").matcher(String.valueOf(error.get("message")));
        if (m.find()) {
            int n = Integer.parseInt(m.group(1));
            return n >= 1 && n <= params.size() ? params.get(n - 1) : null;
        }
        List<Param> nullable = params.stream().filter(Param::nullable).toList();
        return nullable.size() == 1 ? nullable.getFirst() : null;
    }

    private static String shortType(String type) {
        return switch (type) {
            case "character varying" -> "text";
            case "timestamp with time zone" -> "timestamptz";
            case "timestamp without time zone" -> "timestamp";
            case "time without time zone" -> "time";
            case "double precision" -> "float8";
            default -> type;
        };
    }

    /** Writes the queries for {@code marlin db sync} when the build asked for them. */
    static void writeQueries(ProcessingEnvironment env, List<Query> queries) {
        String file = env.getOptions().get(SYNC_OPTION);
        if (file == null || file.isBlank()) {
            return;
        }
        StringBuilder s = new StringBuilder("{\"version\": 1, \"queries\": [");
        for (int i = 0; i < queries.size(); i++) {
            Query q = queries.get(i);
            s.append(i == 0 ? "\n  " : ",\n  ").append("{\"key\": ").append(quote(q.key())).append(", \"method\": ")
                .append(quote(q.method())).append(", \"sql\": ").append(quote(q.sql())).append(", \"params\": [");
            for (int j = 0; j < q.params().size(); j++) {
                Param p = q.params().get(j);
                s.append(j == 0 ? "" : ", ").append("{\"name\": ").append(quote(p.name())).append(", \"type\": ")
                    .append(quote(p.type())).append(", \"nullable\": ").append(p.nullable()).append('}');
            }
            s.append("]}");
        }
        s.append("\n]}\n");
        try {
            Path path = Path.of(file);
            Files.createDirectories(path.toAbsolutePath().getParent());
            Files.writeString(path, s.toString());
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "Couldn't write " + file + " for marlin db sync: "
                + e.getMessage() + ". Check that the build folder is writable.");
        }
    }

    // ------------------------------------------------------------------ drafting migrations

    /** Writes the drafted SQL for {@code marlin g migration}: empty when the entities match the snapshot. */
    void writeDraft() {
        String file = env.getOptions().get(DRAFT_OPTION);
        if (file == null || file.isBlank()) {
            return;
        }
        List<String> statements = new ArrayList<>();
        if (draft != null) {
            draft.values().forEach(statements::addAll);
            statements.addAll(draftedKeys);
        }
        String sql = String.join("\n\n", statements);
        try {
            Path path = Path.of(file);
            Files.createDirectories(path.toAbsolutePath().getParent());
            Files.writeString(path, sql.isEmpty() ? "" : sql + "\n");
            // For `marlin g migration --list-undeclared`: the tables' indexes no record declares.
            List<String> lines = new ArrayList<>();
            undeclared.forEach((table, list) -> list.forEach(i -> lines.add(table + ": " + i)));
            Files.writeString(Path.of(file + ".undeclared"), lines.isEmpty() ? "" : String.join("\n", lines) + "\n");
        } catch (IOException e) {
            env.getMessager().printMessage(Diagnostic.Kind.ERROR, "Couldn't write " + file + " for marlin g migration: "
                + e.getMessage() + ". Check that the build folder is writable.");
        }
    }

    private String createTable(TypeElement type, String table, List<Mapped> mapped, boolean generatedId) {
        List<String> lines = new ArrayList<>();
        List<String> comments = new ArrayList<>();
        for (Mapped m : mapped) {
            String column = m.column().toLowerCase(Locale.ROOT);
            ColumnRules rules = rules(m);
            if (m.id()) {
                lines.add(column + " " + sqlType(m) + (generatedId ? " generated by default as identity" : "") + " primary key");
            } else if (!rules.definition().isEmpty()) {
                lines.add(column + " " + rules.definition());
            } else {
                lines.add(column + " " + sqlType(m) + (nullable(m) ? "" : " not null") + ownDefault(m) + enumCheck(m, column));
            }
            if (!rules.comment().isEmpty()) {
                comments.add("\ncomment on column " + table + "." + column + " is " + literal(rules.comment()) + ";");
            }
        }
        return "-- " + type.getSimpleName() + "\ncreate table " + table + " (\n    " + String.join(",\n    ", lines) + "\n);"
            + String.join("", comments);
    }

    private String addColumn(String table, String where, Mapped m, String column) {
        ColumnRules rules = rules(m);
        String comment = rules.comment().isEmpty() ? ""
            : "\ncomment on column " + table + "." + column + " is " + literal(rules.comment()) + ";";
        if (!rules.definition().isEmpty()) {
            return "-- " + where + "\nalter table " + table + " add column " + column + " " + rules.definition() + ";" + comment;
        }
        return addColumnOnly(table, where, m, column) + comment;
    }

    private String addColumnOnly(String table, String where, Mapped m, String column) {
        String add = "alter table " + table + " add column " + column + " " + sqlType(m);
        if (nullable(m)) {
            return "-- " + where + "\n" + add + enumCheck(m, column) + ";";
        }
        String own = ownDefault(m);
        if (!own.isEmpty()) {
            return "-- " + where + "\n" + add + " not null" + own + enumCheck(m, column) + ";";
        }
        String existing = existingRows(m);
        if (existing == null) {
            return "-- " + where + ": rows that already exist need a value. This fails if " + table + " has rows: add a"
                + " default, or add the column as null, fill it, then set not null.\n" + add + " not null" + enumCheck(m, column)
                + ";";
        }
        return "-- " + where + ": rows that already exist get " + existing + ".\n" + add + " not null default " + existing
            + enumCheck(m, column) + ";";
    }

    /** The natural column type of a component, sized by @Column's length, or precision and scale. */
    private String sqlType(Mapped m) {
        List<String> accepted = accepted(m.type(), m.json());
        String natural = accepted.isEmpty() ? "text" : accepted.getFirst();
        ColumnRules rules = rules(m);
        if (rules.length() > 0 && natural.equals("text")) {
            return "character varying(" + rules.length() + ")";
        }
        if (rules.precision() > 0 && natural.equals("numeric")) {
            return "numeric(" + rules.precision() + "," + rules.scale() + ")";
        }
        int money = moneyScale(m);
        if (money >= 0) {
            return "numeric(19," + money + ")";
        }
        return natural;
    }

    /** The decimals of an {@code @InCurrency} Money component's ISO currency, or -1. */
    private static int moneyScale(Mapped m) {
        if (m.json() || !MoneyTypes.isMoney(m.type())) {
            return -1;
        }
        String code = MoneyTypes.inCurrency(m.element());
        return code == null ? -1 : MoneyTypes.isoScale(code);
    }

    /** A numeric column must keep an {@code @InCurrency} amount's decimals: NGN has 2, so numeric(12,0) can't hold kobo. */
    private boolean checkMoneyScale(Table table, Column column, String place, String where, Mapped m,
                                    BiConsumer<Element, String> fail) {
        int scale = moneyScale(m);
        java.util.regex.Matcher modifier = java.util.regex.Pattern.compile("numeric\\((\\d+),(\\d+)\\)").matcher(column.type());
        if (scale < 0 || !modifier.matches() || Integer.parseInt(modifier.group(2)) >= scale) {
            return true;
        }
        String code = MoneyTypes.inCurrency(m.element());
        int digits = Math.max(19, Integer.parseInt(modifier.group(1)) - Integer.parseInt(modifier.group(2)) + scale);
        if (draft != null) {
            draft(table.qualified(), "-- " + where + " is in " + code + ", which has " + scale + " decimals.\nalter table "
                + table.qualified() + " alter column " + column.name() + " type numeric(" + digits + "," + scale + ");");
            return true;
        }
        fail.accept(m.element(), place + " is " + column.type() + ", but " + where + " is in " + code + ", which has " + scale
            + " decimals. Change the column to numeric(" + digits + "," + scale + ") in a new migration (`marlin g"
            + " migration` drafts it).");
        return false;
    }

    /** The component's @Column rules; none for an encrypted value's blind index. */
    private ColumnRules rules(Mapped m) {
        return m.component().endsWith("(blind index)") || m.encrypted() ? ColumnRules.NONE : ColumnRules.of(env, m.element());
    }

    /**
     * Whether the column may hold null: a reference type marked with an annotation named Nullable,
     * or a deletion time or author, which are null for live rows and work done outside a request.
     */
    private static boolean nullable(Mapped m) {
        if (m.type().getKind().isPrimitive() || m.id() || m.version() || has(m.element(), "TenantId")
            || has(m.element(), "CreatedAt") || has(m.element(), "UpdatedAt")) {
            return false;
        }
        if (has(m.element(), "DeletedAt") || has(m.element(), "CreatedBy") || has(m.element(), "UpdatedBy")) {
            return true;
        }
        if (m.element().getAnnotationMirrors().stream().anyMatch(a -> ((TypeElement) a.getAnnotationType().asElement())
            .getQualifiedName().contentEquals(ColumnRules.COLUMN) && a.getElementValues().entrySet().stream()
            .anyMatch(e -> e.getKey().getSimpleName().contentEquals("nullable") && Boolean.TRUE.equals(e.getValue().getValue())))) {
            return true;
        }
        return m.element().getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().asElement().getSimpleName()
            .contentEquals("Nullable")) || m.type().getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType()
            .asElement().getSimpleName().contentEquals("Nullable"));
    }

    private static boolean has(Element element, String simpleName) {
        return element.getAnnotationMirrors().stream().anyMatch(a -> {
            TypeElement t = (TypeElement) a.getAnnotationType().asElement();
            return t.getQualifiedName().contentEquals("dev.blackmarlin.data." + simpleName);
        });
    }

    /** The default every row gets, which the entity implies: version 0, timestamps now, empty lists. */
    private String ownDefault(Mapped m) {
        if (m.version()) {
            return " default 0";
        }
        if (has(m.element(), "CreatedAt") || has(m.element(), "UpdatedAt")) {
            return " default now()";
        }
        return sqlType(m).endsWith("[]") ? " default '{}'" : "";
    }

    /** A value for rows that exist when a NOT NULL column is added, or null when there's no sensible one. */
    private String existingRows(Mapped m) {
        List<String> values = enumValues(m);
        if (!values.isEmpty()) {
            return values.getFirst();
        }
        return switch (base(sqlType(m))) {
            case "text", "character varying" -> "''";
            case "integer", "bigint", "smallint", "double precision", "real", "numeric" -> "0";
            case "boolean" -> "false";
            case "timestamp with time zone", "timestamp without time zone" -> "now()";
            case "date" -> "current_date";
            default -> null;
        };
    }

    /** {@code " check (status in ('NEW', 'PAID'))"} for an enum component, else empty. */
    private String enumCheck(Mapped m, String column) {
        List<String> values = enumValues(m);
        return values.isEmpty() ? "" : " check (" + column + " in (" + String.join(", ", values) + "))";
    }

    /** The enum's stored values as SQL literals: its names, or its {@code @Stored} values. */
    private List<String> enumValues(Mapped m) {
        if (!(env.getTypeUtils().asElement(m.type()) instanceof TypeElement t) || t.getKind() != ElementKind.ENUM) {
            return List.of();
        }
        Optional<StoredEnums.Info> stored = StoredEnums.info(env, t);
        if (stored.isPresent()) {
            return stored.get().literals();
        }
        return t.getEnclosedElements().stream().filter(e -> e.getKind() == ElementKind.ENUM_CONSTANT)
            .map(e -> "'" + e.getSimpleName() + "'").toList();
    }

    static String quote(String text) {
        StringBuilder s = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '"' -> s.append("\\\"");
                case '\\' -> s.append("\\\\");
                case '\n' -> s.append("\\n");
                case '\r' -> s.append("\\r");
                case '\t' -> s.append("\\t");
                default -> {
                    if (c < 0x20) {
                        s.append(String.format("\\u%04x", (int) c));
                    } else {
                        s.append(c);
                    }
                }
            }
        }
        return s.append('"').toString();
    }

    /** The column type without length, precision or array bounds: {@code character varying(20)[]} is {@code character varying[]}. */
    private static String base(String type) {
        return type.replaceAll("\\([^)]*\\)", "").replaceAll("\\s+\\[", "[").trim();
    }

    private static final List<String> TEXT = List.of("text", "character varying", "character", "citext", "name");

    /** The column types a component can map to, the natural one first. */
    private List<String> accepted(TypeMirror type, boolean json) {
        if (json) {
            return List.of("jsonb", "json");
        }
        switch (type.getKind()) {
            case INT -> {
                return List.of("integer", "smallint");
            }
            case LONG -> {
                return List.of("bigint", "integer", "smallint");
            }
            case SHORT -> {
                return List.of("smallint");
            }
            case DOUBLE -> {
                return List.of("double precision", "real");
            }
            case FLOAT -> {
                return List.of("real");
            }
            case BOOLEAN -> {
                return List.of("boolean");
            }
            case ARRAY -> {
                return ((ArrayType) type).getComponentType().getKind() == TypeKind.BYTE ? List.of("bytea") : List.of();
            }
            case DECLARED -> {
                // below
            }
            default -> {
                return List.of();
            }
        }
        DeclaredType declared = (DeclaredType) type;
        TypeElement element = (TypeElement) declared.asElement();
        if (element.getKind() == ElementKind.ENUM) {
            // A @Stored enum whose values are all numbers is stored as one (ADR 0030).
            return StoredEnums.info(env, element).filter(StoredEnums.Info::numeric).isPresent()
                ? List.of("smallint", "integer", "bigint") : TEXT;
        }
        String name = element.getQualifiedName().toString();
        if (name.equals("java.util.List") && declared.getTypeArguments().size() == 1) {
            return switch (declared.getTypeArguments().getFirst().toString()) {
                case "java.lang.String" -> List.of("text[]", "character varying[]", "citext[]");
                case "java.util.UUID" -> List.of("uuid[]");
                case "java.lang.Integer" -> List.of("integer[]");
                case "java.lang.Long" -> List.of("bigint[]");
                default -> List.of();
            };
        }
        return switch (name) {
            case "java.lang.String" -> TEXT;
            case "java.util.UUID" -> List.of("uuid");
            case "java.lang.Integer" -> List.of("integer", "smallint");
            case "java.lang.Long" -> List.of("bigint", "integer", "smallint");
            case "java.lang.Short" -> List.of("smallint");
            case "java.lang.Double" -> List.of("double precision", "real");
            case "java.lang.Boolean" -> List.of("boolean");
            case "java.math.BigDecimal", MoneyTypes.MONEY -> List.of("numeric");
            case MoneyTypes.CURRENCY -> TEXT;
            case "java.time.Instant", "java.time.OffsetDateTime" -> List.of("timestamp with time zone");
            case "java.time.LocalDateTime" -> List.of("timestamp without time zone");
            case "java.time.LocalDate" -> List.of("date");
            case "java.time.LocalTime" -> List.of("time without time zone");
            default -> List.of();
        };
    }

    /** The Java type that fits a column type, for error messages. */
    private static String suggestedType(String base) {
        return switch (base) {
            case "text", "character varying", "character", "citext", "name" -> "String";
            case "uuid" -> "UUID";
            case "integer" -> "int";
            case "bigint" -> "long";
            case "smallint" -> "short";
            case "double precision" -> "double";
            case "real" -> "float";
            case "boolean" -> "boolean";
            case "numeric" -> "BigDecimal";
            case "timestamp with time zone" -> "Instant";
            case "timestamp without time zone" -> "LocalDateTime";
            case "date" -> "LocalDate";
            case "time without time zone" -> "LocalTime";
            case "bytea" -> "byte[]";
            case "jsonb", "json" -> "@Json SomeRecord";
            case "text[]", "character varying[]", "citext[]" -> "List<String>";
            case "uuid[]" -> "List<UUID>";
            case "integer[]" -> "List<Integer>";
            case "bigint[]" -> "List<Long>";
            default -> null;
        };
    }

    private static String suggestion(String base) {
        String type = suggestedType(base);
        return type == null ? "marlin-data has no Java type for " + base : "Make the component " + type;
    }

    private static String describe(Mapped m) {
        String simple = MarlinProcessor.simple(m.type().toString());
        return m.json() ? "@Json " + simple : simple;
    }

    private String boxed(TypeMirror primitive) {
        return MarlinProcessor.simple(env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) primitive)
            .getQualifiedName().toString());
    }

    private static String camel(String column) {
        StringBuilder s = new StringBuilder();
        boolean upper = false;
        for (char c : column.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                s.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return s.toString();
    }

    /** " Did you mean x?" for the closest name within a few edits, or "". */
    private static String closest(String name, List<String> candidates) {
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (String candidate : candidates) {
            int d = distance(name, candidate);
            if (d < bestDistance) {
                best = candidate;
                bestDistance = d;
            }
        }
        return best != null && bestDistance <= Math.max(2, name.length() / 3) ? " Did you mean " + best + "?" : "";
    }

    private static int distance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] swap = prev;
            prev = cur;
            cur = swap;
        }
        return prev[b.length()];
    }

    // ------------------------------------------------------------------ JSON

    /** Enough JSON for db/schema.json: objects, arrays, strings, numbers (as Double), booleans, null. */
    static final class JsonReader {

        private final String s;
        private int i;

        JsonReader(String s) {
            this.s = s;
        }

        Object read() {
            Object value = value();
            space();
            if (i != s.length()) {
                throw error("unexpected text after the JSON");
            }
            return value;
        }

        private Object value() {
            space();
            if (i >= s.length()) {
                throw error("unexpected end");
            }
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<>();
            i++;
            space();
            if (peek('}')) {
                i++;
                return map;
            }
            while (true) {
                space();
                if (!peek('"')) {
                    throw error("expected a key");
                }
                String key = string();
                space();
                expect(':');
                map.put(key, value());
                space();
                if (peek(',')) {
                    i++;
                } else {
                    expect('}');
                    return map;
                }
            }
        }

        private List<Object> array() {
            List<Object> list = new ArrayList<>();
            i++;
            space();
            if (peek(']')) {
                i++;
                return list;
            }
            while (true) {
                list.add(value());
                space();
                if (peek(',')) {
                    i++;
                } else {
                    expect(']');
                    return list;
                }
            }
        }

        private String string() {
            i++;
            StringBuilder out = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                if (i >= s.length()) {
                    break;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case 'r' -> out.append('\r');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'u' -> {
                        if (i + 4 > s.length()) {
                            throw error("bad \\u escape");
                        }
                        out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> out.append(e);
                }
            }
            throw error("unterminated string");
        }

        private Object literal(String word, Object value) {
            if (!s.startsWith(word, i)) {
                throw error("unexpected character");
            }
            i += word.length();
            return value;
        }

        private Double number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            if (start == i) {
                throw error("unexpected character");
            }
            return Double.valueOf(s.substring(start, i));
        }

        private void space() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        private boolean peek(char c) {
            return i < s.length() && s.charAt(i) == c;
        }

        private void expect(char c) {
            if (!peek(c)) {
                throw error("expected '" + c + "'");
            }
            i++;
        }

        private IllegalArgumentException error(String what) {
            return new IllegalArgumentException(what + " at character " + i);
        }
    }
}
