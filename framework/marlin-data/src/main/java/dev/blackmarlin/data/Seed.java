package dev.blackmarlin.data;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.config.Config;
import java.io.PrintStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

/**
 * {@code marlin seed} (ADR 0060): runs the app's {@link Seeder}s, then fills the tables of its
 * {@code @Table} records, and the many-to-many tables between them, with made-up rows.
 *
 * <p>What a column holds comes from the database itself (types, lengths, nullability, defaults,
 * foreign keys, unique indexes, enum types) and from the processor's catalog (enum values,
 * {@code @Encrypt}, {@code @TenantId}, {@code @CreatedAt} and the other markers). Parents are filled
 * before the tables that point at them. Each row is inserted on its own, so a row the database
 * refuses doesn't undo the others. Postgres only, as marlin-data is.
 */
final class Seed {

    /** What {@code marlin seed} passes, as {@code marlin.seed.*}. */
    record Settings(int count, long seed, Set<String> only, Set<String> skip, boolean rows, String tenant) {

        static Settings of(Config config) {
            long seed = config.lookup("marlin.seed.seed").map(String::trim).filter(s -> !s.isEmpty()).map(Long::parseLong)
                .orElseGet(() -> Math.floorMod(System.nanoTime(), 100_000L));
            return new Settings(Math.max(0, config.getInt("marlin.seed.count", 10)), seed, names(config, "marlin.seed.only"),
                names(config, "marlin.seed.skip"), config.getBoolean("marlin.seed.rows", true),
                config.getString("marlin.seed.tenant", "default"));
        }

        private static Set<String> names(Config config, String key) {
            Set<String> names = new LinkedHashSet<>();
            for (String part : config.getString(key, "").split(",")) {
                if (!part.isBlank()) {
                    names.add(part.trim().toLowerCase(Locale.ROOT));
                }
            }
            return names;
        }
    }

    record DbColumn(String name, String dataType, String udt, int maxLength, int precision, int scale, boolean nullable,
                    String defaultValue, boolean identity, boolean generated) {

        boolean filledByDatabase() {
            return identity || generated || (defaultValue != null && defaultValue.startsWith("nextval("));
        }
    }

    record ForeignKey(String name, List<String> columns, String refTable, List<String> refColumns) {
    }

    record DbTable(String name, List<DbColumn> columns, List<ForeignKey> keys, List<List<String>> uniques) {

        DbColumn column(String name) {
            return columns.stream().filter(c -> c.name().equals(name)).findFirst().orElse(null);
        }
    }

    /** A {@code @Table} record's column as the catalog describes it. */
    record Described(String javaType, List<String> markers, List<String> values) {

        boolean marked(String marker) {
            return markers.stream().anyMatch(m -> m.equals(marker) || m.startsWith(marker + "("));
        }

        /** The blind index column of a searchable {@code @Encrypt} column. */
        Optional<String> indexColumn() {
            return markers.stream().filter(m -> m.startsWith("@Encrypt(searchable, index ")).findFirst()
                .map(m -> m.substring("@Encrypt(searchable, index ".length(), m.length() - 1));
        }
    }

    private final Db db;
    private final Settings settings;
    private final PrintStream out;
    private final OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
    private final Map<String, List<Map<String, Object>>> parents = new HashMap<>();

    Seed(Db db, Settings settings, PrintStream out) {
        this.db = db;
        this.settings = settings;
        this.out = out;
    }

    /** The command: refuses prod, runs the seeders, fills the tables. Returns the exit code. */
    static int run(MarlinApp app, ClassLoader loader) throws Exception {
        Config config = app.config();
        PrintStream out = System.out;
        if (config.hasProfile("prod")) {
            System.err.println("marlin seed refuses the prod profile: it writes made-up rows. Run it with the dev profile (the default),"
                + " or another profile whose database you can fill.");
            return 1;
        }
        Optional<Db> db = app.container().find(Db.class);
        if (db.isEmpty()) {
            System.err.println("marlin seed needs a Db provider, such as the DatabaseModule `marlin add postgres` writes.");
            return 1;
        }
        Settings settings = Settings.of(config);
        List<Seeder> seeders = seeders(app);
        for (Seeder seeder : seeders) {
            seeder.seed();
            out.println("Ran " + seeder.getClass().getSimpleName());
        }
        if (!settings.rows()) {
            out.println(seeders.isEmpty() ? "No seeders, and generated rows are off (--no-rows): nothing to do." : "Generated rows are off (--no-rows).");
            return 0;
        }
        return new Seed(db.get(), settings, out).fill(entities(DataFeature.catalog(loader)));
    }

    /** The app's seeders, each once, lowest order first. */
    static List<Seeder> seeders(MarlinApp app) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(Seeder.class::isInstance).filter(seen::add).map(Seeder.class::cast)
            .sorted(Comparator.comparingInt(Seeder::order).thenComparing(s -> s.getClass().getName())).toList();
    }

    /** Table name to its columns as the catalog describes them, from {@code marlin-data.json}. */
    @SuppressWarnings("unchecked")
    static Map<String, Map<String, Described>> entities(Map<String, Object> catalog) {
        Map<String, Map<String, Described>> tables = new LinkedHashMap<>();
        if (!(catalog.get("entities") instanceof List<?> entities)) {
            return tables;
        }
        for (Object e : entities) {
            if (!(e instanceof Map<?, ?> entity) || !(entity.get("table") instanceof String table)) {
                continue;
            }
            Map<String, Described> columns = new LinkedHashMap<>();
            if (entity.get("columns") instanceof List<?> list) {
                for (Object c : list) {
                    Map<String, Object> column = (Map<String, Object>) c;
                    columns.put(String.valueOf(column.get("column")), new Described(String.valueOf(column.get("javaType")),
                        column.get("markers") instanceof List<?> m ? (List<String>) m : List.of(),
                        column.get("values") instanceof List<?> v ? (List<String>) v : null));
                }
            }
            tables.put(table, columns);
        }
        return tables;
    }

    int fill(Map<String, Map<String, Described>> entities) {
        if (entities.isEmpty()) {
            out.println("No @Table records, so there are no tables to fill.");
            return 0;
        }
        String version = db.queryOne("select version()", r -> r.getString(1)).orElse("");
        if (!version.startsWith("PostgreSQL")) {
            System.err.println("marlin seed fills Postgres tables, and this database is " + version.split(",")[0]
                + ". Write a Seeder (`marlin g seed <name>`) and run `marlin seed --no-rows`.");
            return 1;
        }
        Map<String, DbTable> tables = tables();
        List<String> notes = new ArrayList<>();
        Set<String> chosen = new LinkedHashSet<>();
        for (String table : entities.keySet()) {
            if (internal(table)) {
                continue; // Marlin's own tables (accounts, outbox, jobs): rows there mean something.
            }
            if (!tables.containsKey(table)) {
                notes.add("Skipped " + table + ": it isn't in the database. Add a migration that creates it.");
            } else if (wanted(table)) {
                chosen.add(table);
            }
        }
        // Many-to-many tables between them: no record of their own, only keys to two of them.
        for (DbTable t : tables.values()) {
            if (!entities.containsKey(t.name()) && joins(t, chosen) && wanted(t.name())) {
                chosen.add(t.name());
            }
        }
        for (String name : settings.only()) {
            if (!chosen.contains(name)) {
                notes.add("--only " + name + ": no @Table record or many-to-many table has that name.");
            }
        }
        List<String> order;
        try {
            order = ordered(chosen, tables);
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            return 1;
        }
        out.println("Seed " + settings.seed() + " (pass --seed " + settings.seed() + " for the same rows again)");
        int width = order.stream().mapToInt(String::length).max().orElse(0);
        for (String table : order) {
            Map<String, Described> described = entities.getOrDefault(table, Map.of());
            try {
                Filled filled = fill(tables.get(table), described, tables);
                out.println("  " + pad(table, width) + "  " + filled.rows() + (filled.rows() == 1 ? " row" : " rows")
                    + (filled.why() == null ? "" : "  (" + filled.why() + ")"));
            } catch (RuntimeException e) {
                System.err.println("Couldn't fill " + table + ": " + e.getMessage() + "\nFill it with a Seeder (`marlin g seed "
                    + table + "`) and leave it out with --skip " + table + ".");
                return 1;
            }
        }
        notes.forEach(out::println);
        return 0;
    }

    private boolean wanted(String table) {
        String t = table.toLowerCase(Locale.ROOT);
        return (settings.only().isEmpty() || settings.only().contains(t)) && !settings.skip().contains(t);
    }

    private static boolean internal(String table) {
        return table.startsWith("marlin_") || table.equals("flyway_schema_history");
    }

    private static boolean joins(DbTable t, Set<String> chosen) {
        if (internal(t.name())) {
            return false;
        }
        long links = t.keys().stream().filter(k -> chosen.contains(k.refTable())).count();
        if (links < 2) {
            return false;
        }
        Set<String> keyed = new HashSet<>();
        t.keys().forEach(k -> keyed.addAll(k.columns()));
        return t.columns().stream().allMatch(c -> keyed.contains(c.name()) || c.nullable() || c.defaultValue() != null
            || c.filledByDatabase());
    }

    /** Parents before the tables that point at them; a key to the table itself doesn't count. */
    private static List<String> ordered(Set<String> chosen, Map<String, DbTable> tables) {
        List<String> order = new ArrayList<>();
        Set<String> left = new LinkedHashSet<>(chosen);
        while (!left.isEmpty()) {
            String next = left.stream().filter(t -> tables.get(t).keys().stream()
                .noneMatch(k -> !k.refTable().equals(t) && left.contains(k.refTable()) && required(tables.get(t), k)))
                .findFirst().orElse(null);
            if (next == null) {
                throw new IllegalStateException("marlin seed can't order " + left + ": their required foreign keys point at each other."
                    + " Fill one with a Seeder (`marlin g seed <name>`) and leave it out with --skip.");
            }
            order.add(next);
            left.remove(next);
        }
        return order;
    }

    private static boolean required(DbTable table, ForeignKey key) {
        return key.columns().stream().anyMatch(c -> !table.column(c).nullable());
    }

    record Filled(int rows, String why) {
    }

    private Filled fill(DbTable table, Map<String, Described> described, Map<String, DbTable> tables) {
        Random random = new Random(settings.seed() * 31 + table.name().hashCode());
        SeedValues values = new SeedValues(random, now);
        Map<String, ForeignKey> keyOf = new HashMap<>();
        table.keys().forEach(k -> k.columns().forEach(c -> keyOf.put(c, k)));
        Map<String, String> indexOf = new HashMap<>();
        described.forEach((column, d) -> d.indexColumn().ifPresent(index -> indexOf.put(index, column)));
        List<DbColumn> written = table.columns().stream().filter(c -> !c.filledByDatabase()).filter(c -> !skipDefault(c, described))
            .toList();
        if (written.isEmpty()) {
            return new Filled(0, "every column is filled by the database");
        }
        List<Set<List<Object>>> seen = new ArrayList<>();
        List<List<String>> uniques = table.uniques().stream().filter(u -> written.stream().map(DbColumn::name).toList().containsAll(u))
            .toList();
        for (List<String> unique : uniques) {
            seen.add(existing(table.name(), unique, described));
        }
        String sql = insert(table.name(), written);
        int rows = 0;
        for (int row = 0; row < settings.count(); row++) {
            Map<String, Object> made = null;
            // Retries change only the columns of the unique indexes the row clashed with.
            Set<String> clashed = new HashSet<>();
            for (int attempt = 0; attempt < 30 && made == null; attempt++) {
                Map<String, Object> candidate = row(table, written, described, keyOf, indexOf, values, row, attempt, clashed);
                if (candidate == null) {
                    return new Filled(rows, "a required foreign key has no rows to point at");
                }
                boolean clash = false;
                for (int u = 0; u < uniques.size(); u++) {
                    if (seen.get(u).contains(tuple(candidate, uniques.get(u)))) {
                        clash = true;
                        clashed.addAll(uniques.get(u));
                    }
                }
                if (clash) {
                    continue;
                }
                Object[] params = new Object[written.size()];
                for (int i = 0; i < written.size(); i++) {
                    params[i] = candidate.get(written.get(i).name());
                }
                try {
                    db.update(sql, params);
                    made = candidate;
                } catch (DataException e) {
                    // A unique index this can't compare ahead, such as one on lower(email): make the row again.
                    if (!"23505".equals(e.sqlState())) {
                        throw e;
                    }
                    clashed.addAll(written.stream().map(DbColumn::name).toList());
                }
            }
            if (made == null) {
                return new Filled(rows, "stopped: no more unique values to make");
            }
            for (int u = 0; u < uniques.size(); u++) {
                seen.get(u).add(tuple(made, uniques.get(u)));
            }
            rows++;
            if (table.keys().stream().anyMatch(k -> k.refTable().equals(table.name()))) {
                parents.remove(table.name());
            }
        }
        parents.remove(table.name());
        return new Filled(rows, null);
    }

    /** A column the database fills well by itself, such as {@code version bigint default 0}. */
    private static boolean skipDefault(DbColumn c, Map<String, Described> described) {
        Described d = described.get(c.name());
        return c.defaultValue() != null && d != null && (d.marked("@Version") || (d.marked("@Id") && !c.dataType().equals("uuid")));
    }

    /** The values of one row, by column; null when a required parent has no rows. */
    private Map<String, Object> row(DbTable table, List<DbColumn> written, Map<String, Described> described, Map<String, ForeignKey> keyOf,
                                    Map<String, String> indexOf, SeedValues values, int row, int attempt, Set<String> clashed) {
        Map<String, Object> made = new LinkedHashMap<>();
        Map<String, Object> plain = new HashMap<>();
        SeedValues.Person person = values.person();
        Map<ForeignKey, Map<String, Object>> picked = new HashMap<>();
        for (DbColumn c : written) {
            Described d = described.get(c.name());
            ForeignKey key = keyOf.get(c.name());
            if (key != null) {
                Map<String, Object> parent = picked.computeIfAbsent(key, k -> pickParent(k, table, values));
                if (parent == null) {
                    if (!c.nullable()) {
                        return null;
                    }
                    made.put(c.name(), null);
                } else if (c.nullable() && !table.name().equals(key.refTable()) && values.random().nextInt(5) == 0 && attempt == 0) {
                    made.put(c.name(), null);
                } else {
                    made.put(c.name(), parent.get(key.refColumns().get(key.columns().indexOf(c.name()))));
                }
                continue;
            }
            if (indexOf.containsKey(c.name())) {
                continue; // after its encrypted column, from the same plain value
            }
            Object value = value(table.name(), c, d, values, person, row, clashed.contains(c.name()) ? attempt : 0, made);
            if (d != null && d.marked("@Encrypt") && value != null) {
                plain.put(c.name(), value);
                value = Sql.encrypt(value, table.name() + "." + c.name());
            }
            made.put(c.name(), value);
        }
        indexOf.forEach((index, column) -> {
            if (made.containsKey(column)) {
                Object value = plain.get(column);
                made.put(index, value == null ? null : Sql.index(value, table.name() + "." + column));
            }
        });
        return made;
    }

    private Map<String, Object> pickParent(ForeignKey key, DbTable table, SeedValues values) {
        List<Map<String, Object>> rows = parents.computeIfAbsent(key.refTable(), t -> load(key));
        return rows.isEmpty() ? null : values.pick(rows);
    }

    private List<Map<String, Object>> load(ForeignKey key) {
        String columns = String.join(", ", key.refColumns().stream().map(Seed::quote).toList());
        return db.query("select " + columns + " from " + quote(key.refTable()) + " order by " + columns + " limit 1000", r -> {
            Map<String, Object> row = new HashMap<>();
            for (int i = 0; i < key.refColumns().size(); i++) {
                row.put(key.refColumns().get(i), r.getObject(i + 1));
            }
            return row;
        });
    }

    private Object value(String table, DbColumn c, Described d, SeedValues values, SeedValues.Person person, int row, int attempt,
                         Map<String, Object> made) {
        String name = c.name();
        if (d != null) {
            if (d.marked("@TenantId")) {
                return settings.tenant();
            }
            if (d.marked("@Version")) {
                return c.dataType().equals("bigint") ? (Object) 0L : (Object) 0;
            }
            if (d.marked("@DeletedAt")) {
                return null;
            }
            if (d.marked("@CreatedBy") || d.marked("@UpdatedBy")) {
                return "marlin-seed";
            }
            if (d.marked("@UpdatedAt") && made.values().stream().anyMatch(OffsetDateTime.class::isInstance)) {
                OffsetDateTime created = (OffsetDateTime) made.values().stream().filter(OffsetDateTime.class::isInstance).findFirst()
                    .orElseThrow();
                OffsetDateTime updated = created.plusHours(values.random().nextInt(240));
                return temporal(c, updated.isAfter(now) ? now : updated);
            }
            if (d.values() != null && !d.values().isEmpty()) {
                String v = values.pick(d.values());
                return isWhole(c) ? (Object) Long.valueOf(v).intValue() : v;
            }
            if (d.marked("@Encrypt")) {
                if (d.marked("@Json")) {
                    return Sql.json(Map.of());
                }
                return d.javaType().equals("byte[]") ? values.bytes() : values.text(name, 0, person, row);
            }
        }
        if (c.nullable() && values.random().nextInt(10) == 0 && attempt == 0 && (d == null || !d.marked("@Id"))) {
            return null;
        }
        return switch (c.dataType()) {
            case "text", "character varying", "character" -> unique(values.text(name, c.maxLength(), person, row), attempt, c, values);
            case "smallint" -> (Object) (int) whole(values, name, Short.MAX_VALUE, attempt, 1000);
            case "integer" -> (Object) (int) whole(values, name, Integer.MAX_VALUE, attempt, 100_000);
            case "bigint" -> (Object) whole(values, name, Long.MAX_VALUE, attempt, 1_000_000);
            case "numeric" -> values.decimal(name, c.precision(), c.precision() == 0 ? 2 : c.scale());
            case "real", "double precision" -> values.floating();
            case "boolean" -> values.bool();
            case "uuid" -> values.uuid();
            case "date" -> values.date(name);
            case "timestamp with time zone" -> values.moment(name);
            case "timestamp without time zone" -> values.localMoment(name);
            case "time without time zone" -> values.time();
            case "json", "jsonb" -> json(c, d);
            case "bytea" -> values.bytes();
            case "inet", "cidr" -> values.inet();
            case "interval" -> (1 + values.random().nextInt(30)) + " days";
            case "ARRAY" -> array(c, values);
            case "USER-DEFINED" -> userDefined(table, c, values, person, row);
            default -> {
                if (c.nullable()) {
                    yield null;
                }
                throw new IllegalStateException("there's no way to make a " + c.dataType() + " value for " + table + "." + name);
            }
        };
    }

    /** A whole number; after a few clashes with a unique index, spread wider. */
    private static long whole(SeedValues values, String name, long max, int attempt, int spread) {
        long value = values.whole(name, max) + (attempt > 2 ? values.random().nextInt(spread) : 0);
        return Math.min(value, max);
    }

    private static Object temporal(DbColumn c, OffsetDateTime moment) {
        return c.dataType().equals("timestamp without time zone") ? moment.toLocalDateTime() : moment;
    }

    private static boolean isWhole(DbColumn c) {
        return c.dataType().equals("smallint") || c.dataType().equals("integer") || c.dataType().equals("bigint");
    }

    private static String unique(String text, int attempt, DbColumn c, SeedValues values) {
        if (attempt < 3) {
            return text;
        }
        String suffix = "-" + values.random().nextInt(100_000);
        int max = c.maxLength() > 0 ? c.maxLength() : Integer.MAX_VALUE;
        return text.length() + suffix.length() <= max ? text + suffix : (text + suffix).substring(Math.max(0, text.length() + suffix.length() - max));
    }

    private static Object json(DbColumn c, Described d) {
        String type = d == null ? "" : d.javaType();
        if (type.startsWith("List") || type.startsWith("Set") || type.startsWith("Collection")) {
            return Sql.json(List.of());
        }
        if (c.nullable() && !type.startsWith("Map")) {
            return Sql.json(null);
        }
        return Sql.json(Map.of());
    }

    private static Object array(DbColumn c, SeedValues values) {
        String element = c.udt().startsWith("_") ? c.udt().substring(1) : c.udt();
        return switch (element) {
            case "text", "varchar", "bpchar" -> Sql.array("text", values.words(1 + values.random().nextInt(3)));
            case "uuid" -> Sql.array("uuid", List.of(values.uuid()));
            case "int2", "int4" -> Sql.array("integer", List.of(1 + values.random().nextInt(100)));
            case "int8" -> Sql.array("bigint", List.of((long) 1 + values.random().nextInt(100)));
            default -> Sql.array(element, List.of());
        };
    }

    private Object userDefined(String table, DbColumn c, SeedValues values, SeedValues.Person person, int row) {
        List<String> labels = enumLabels().get(c.udt());
        if (labels != null && !labels.isEmpty()) {
            return values.pick(labels);
        }
        if (c.udt().equals("citext")) {
            return values.text(c.name(), 0, person, row);
        }
        if (c.nullable()) {
            return null;
        }
        throw new IllegalStateException("there's no way to make a " + c.udt() + " value for " + table + "." + c.name());
    }

    private Map<String, List<String>> enumLabels;

    private Map<String, List<String>> enumLabels() {
        if (enumLabels == null) {
            enumLabels = new HashMap<>();
            db.query("select t.typname, e.enumlabel from pg_type t join pg_enum e on e.enumtypid = t.oid"
                + " join pg_namespace n on n.oid = t.typnamespace where n.nspname = current_schema() order by t.typname, e.enumsortorder",
                r -> enumLabels.computeIfAbsent(r.getString(1), k -> new ArrayList<>()).add(r.getString(2)));
        }
        return enumLabels;
    }

    /** The values already in a unique index's columns, so new rows don't collide with them. */
    private Set<List<Object>> existing(String table, List<String> unique, Map<String, Described> described) {
        Set<List<Object>> seen = new HashSet<>();
        // Encrypted values and blind indexes can't be compared with new plain ones; the database checks those.
        boolean opaque = unique.stream().anyMatch(c -> {
            Described d = described.get(c);
            return d != null && d.marked("@Encrypt") || described.values().stream().anyMatch(x -> x.indexColumn().filter(c::equals).isPresent());
        });
        if (opaque) {
            return seen;
        }
        String columns = String.join(", ", unique.stream().map(Seed::quote).toList());
        db.query("select " + columns + " from " + quote(table), r -> {
            List<Object> t = new ArrayList<>();
            for (int i = 1; i <= unique.size(); i++) {
                t.add(normal(r.getObject(i)));
            }
            return seen.add(t);
        });
        return seen;
    }

    private static List<Object> tuple(Map<String, Object> row, List<String> columns) {
        List<Object> t = new ArrayList<>();
        for (String c : columns) {
            t.add(normal(row.get(c)));
        }
        return t;
    }

    /** Values compared as the database would: numbers by value, encrypted ones never equal. */
    private static Object normal(Object value) {
        return switch (value) {
            case Number n -> new java.math.BigDecimal(n.toString()).stripTrailingZeros();
            case Sql.Value v -> new Object();
            case null, default -> value;
        };
    }

    private String insert(String table, List<DbColumn> columns) {
        List<String> names = new ArrayList<>();
        List<String> marks = new ArrayList<>();
        for (DbColumn c : columns) {
            names.add(quote(c.name()));
            marks.add(switch (c.dataType()) {
                case "inet", "cidr", "interval" -> "cast(? as " + c.dataType() + ")";
                case "USER-DEFINED" -> enumLabels().containsKey(c.udt()) ? "cast(? as " + quote(c.udt()) + ")" : "?";
                default -> "?";
            });
        }
        return "insert into " + quote(table) + " (" + String.join(", ", names) + ") values (" + String.join(", ", marks) + ")";
    }

    /** The current schema's tables: columns, foreign keys and unique indexes. */
    private Map<String, DbTable> tables() {
        Map<String, List<DbColumn>> columns = new LinkedHashMap<>();
        db.query("""
            select c.table_name, c.column_name, c.data_type, c.udt_name, c.character_maximum_length, c.numeric_precision,
                   c.numeric_scale, c.is_nullable, c.column_default, c.is_identity, c.is_generated
            from information_schema.columns c
            join information_schema.tables t on t.table_schema = c.table_schema and t.table_name = c.table_name
            where c.table_schema = current_schema() and t.table_type = 'BASE TABLE'
            order by c.table_name, c.ordinal_position""", r -> columns.computeIfAbsent(r.getString(1), k -> new ArrayList<>()).add(
            new DbColumn(r.getString(2), r.getString(3), r.getString(4), r.getInt(5), r.getInt(6), r.getInt(7),
                "YES".equals(r.getString(8)), r.getString(9), "YES".equals(r.getString(10)), "ALWAYS".equals(r.getString(11)))));
        Map<String, Map<String, ForeignKey>> keys = new HashMap<>();
        db.query("""
            select cl.relname, con.conname, a.attname, rcl.relname, ra.attname
            from pg_constraint con
            join pg_class cl on cl.oid = con.conrelid
            join pg_namespace n on n.oid = cl.relnamespace
            join pg_class rcl on rcl.oid = con.confrelid
            cross join lateral unnest(con.conkey, con.confkey) with ordinality as k(attnum, refnum, ord)
            join pg_attribute a on a.attrelid = con.conrelid and a.attnum = k.attnum
            join pg_attribute ra on ra.attrelid = con.confrelid and ra.attnum = k.refnum
            where con.contype = 'f' and n.nspname = current_schema()
            order by cl.relname, con.conname, k.ord""", r -> {
            ForeignKey key = keys.computeIfAbsent(r.getString(1), k -> new LinkedHashMap<>()).computeIfAbsent(r.getString(2),
                k -> new ForeignKey(k, new ArrayList<>(), rs(r, 4), new ArrayList<>()));
            key.columns().add(r.getString(3));
            key.refColumns().add(r.getString(5));
            return key;
        });
        Map<String, List<List<String>>> uniques = new HashMap<>();
        db.query("""
            select cl.relname, array_to_string(array(
                     select a.attname from unnest(ix.indkey) with ordinality as k(attnum, ord)
                     join pg_attribute a on a.attrelid = cl.oid and a.attnum = k.attnum order by k.ord), ','),
                   cardinality(ix.indkey::int2[]) as size
            from pg_index ix
            join pg_class cl on cl.oid = ix.indrelid
            join pg_namespace n on n.oid = cl.relnamespace
            where ix.indisunique and n.nspname = current_schema()""", r -> {
            List<String> cols = List.of(r.getString(2).split(","));
            // An index on an expression has fewer named columns than keys; its values aren't compared here.
            if (!r.getString(2).isEmpty() && cols.size() == r.getInt(3)) {
                uniques.computeIfAbsent(r.getString(1), k -> new ArrayList<>()).add(cols);
            }
            return cols;
        });
        Map<String, DbTable> tables = new LinkedHashMap<>();
        columns.forEach((name, cols) -> tables.put(name, new DbTable(name, cols,
            List.copyOf(keys.getOrDefault(name, Map.of()).values()), uniques.getOrDefault(name, List.of()))));
        return tables;
    }

    private static String rs(ResultSet r, int column) {
        try {
            return r.getString(column);
        } catch (SQLException e) {
            throw new DataException("Cannot read the database's foreign keys: " + e.getMessage(), e);
        }
    }

    private static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    private static String pad(String s, int width) {
        return s + " ".repeat(Math.max(0, width - s.length()));
    }
}
