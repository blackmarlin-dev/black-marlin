package dev.blackmarlin.data;

import dev.blackmarlin.core.http.HttpStatusException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the SQL workspace (ADR 0074) shows beside the editor: every schema, table, view and
 * materialized view with its columns, keys and indexes, read from {@code pg_catalog}; and a page of
 * one table's rows, filtered and sorted, with SQL built only from names the catalog confirmed.
 */
final class ConsoleSchema {

    /** Rows counted for a table page before the count says "more than". */
    static final int COUNT_LIMIT = 10_000;

    private static final String SYSTEM = "n.nspname not in ('pg_catalog', 'information_schema') and n.nspname not like 'pg\\_toast%'"
        + " and n.nspname not like 'pg\\_temp\\_%'";
    private static final String KINDS = "c.relkind in ('r', 'p', 'v', 'm', 'f')";

    private ConsoleSchema() {
    }

    /** The catalog: the connection, then each schema with its relations. */
    static Map<String, Object> read(Connection c) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("connection", connection(c));
        Map<String, List<Map<String, Object>>> bySchema = new LinkedHashMap<>();
        try (PreparedStatement s = c.prepareStatement("select n.nspname from pg_namespace n where " + SYSTEM + " order by n.nspname");
            ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                bySchema.put(rs.getString(1), new ArrayList<>());
            }
        }
        Map<Long, Map<String, Object>> relations = new LinkedHashMap<>();
        try (PreparedStatement s = c.prepareStatement("""
                select c.oid, n.nspname, c.relname, c.relkind, c.reltuples::bigint, obj_description(c.oid, 'pg_class')
                from pg_class c join pg_namespace n on n.oid = c.relnamespace
                where %s and %s and not c.relispartition
                order by n.nspname, c.relname""".formatted(KINDS, SYSTEM));
            ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("name", rs.getString(3));
                r.put("kind", switch (rs.getString(4)) {
                    case "v" -> "view";
                    case "m" -> "materialized view";
                    case "f" -> "foreign table";
                    case "p" -> "partitioned table";
                    default -> "table";
                });
                long estimate = rs.getLong(5);
                // -1: never analyzed, so Postgres doesn't know yet.
                r.put("estimate", estimate < 0 ? null : estimate);
                r.put("comment", rs.getString(6));
                r.put("columns", new ArrayList<>());
                r.put("primaryKey", new ArrayList<>());
                r.put("foreignKeys", new ArrayList<>());
                r.put("indexes", new ArrayList<>());
                relations.put(rs.getLong(1), r);
                bySchema.computeIfAbsent(rs.getString(2), k -> new ArrayList<>()).add(r);
            }
        }
        Map<Long, Map<Integer, String>> names = new HashMap<>();
        try (PreparedStatement s = c.prepareStatement("""
                select a.attrelid, a.attnum, a.attname, format_type(a.atttypid, a.atttypmod), a.attnotnull,
                       pg_get_expr(d.adbin, d.adrelid), a.attidentity, a.attgenerated, col_description(a.attrelid, a.attnum)
                from pg_attribute a
                join pg_class c on c.oid = a.attrelid join pg_namespace n on n.oid = c.relnamespace
                left join pg_attrdef d on d.adrelid = a.attrelid and d.adnum = a.attnum
                where a.attnum > 0 and not a.attisdropped and %s and %s and not c.relispartition
                order by a.attrelid, a.attnum""".formatted(KINDS, SYSTEM));
            ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> r = relations.get(rs.getLong(1));
                if (r == null) {
                    continue;
                }
                Map<String, Object> col = new LinkedHashMap<>();
                col.put("name", rs.getString(3));
                col.put("type", rs.getString(4));
                col.put("nullable", !rs.getBoolean(5));
                String identity = rs.getString(7);
                String generated = rs.getString(8);
                col.put("default", rs.getString(6));
                col.put("identity", identity == null || identity.isEmpty() ? null : "a".equals(identity) ? "always" : "by default");
                col.put("generated", generated != null && !generated.isEmpty());
                col.put("comment", rs.getString(9));
                list(r, "columns").add(col);
                names.computeIfAbsent(rs.getLong(1), k -> new HashMap<>()).put(rs.getInt(2), rs.getString(3));
            }
        }
        try (PreparedStatement s = c.prepareStatement("""
                select con.conrelid, con.contype, con.conname, con.conkey, con.confrelid, con.confkey, fn.nspname, fc.relname
                from pg_constraint con
                join pg_class c on c.oid = con.conrelid join pg_namespace n on n.oid = c.relnamespace
                left join pg_class fc on fc.oid = con.confrelid left join pg_namespace fn on fn.oid = fc.relnamespace
                where con.contype in ('p', 'f') and %s
                order by con.conrelid, con.conname""".formatted(SYSTEM));
            ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> r = relations.get(rs.getLong(1));
                if (r == null) {
                    continue;
                }
                List<String> columns = columnNames(names.get(rs.getLong(1)), rs.getArray(4));
                if ("p".equals(rs.getString(2))) {
                    r.put("primaryKey", columns);
                } else {
                    Map<String, Object> fk = new LinkedHashMap<>();
                    fk.put("name", rs.getString(3));
                    fk.put("columns", columns);
                    fk.put("schema", rs.getString(7));
                    fk.put("table", rs.getString(8));
                    fk.put("references", columnNames(names.get(rs.getLong(5)), rs.getArray(6)));
                    list(r, "foreignKeys").add(fk);
                }
            }
        }
        try (PreparedStatement s = c.prepareStatement("""
                select i.indrelid, ic.relname, pg_get_indexdef(i.indexrelid), i.indisunique, i.indisprimary
                from pg_index i
                join pg_class ic on ic.oid = i.indexrelid
                join pg_class c on c.oid = i.indrelid join pg_namespace n on n.oid = c.relnamespace
                where %s
                order by i.indrelid, i.indisprimary desc, ic.relname""".formatted(SYSTEM));
            ResultSet rs = s.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> r = relations.get(rs.getLong(1));
                if (r == null) {
                    continue;
                }
                Map<String, Object> index = new LinkedHashMap<>();
                index.put("name", rs.getString(2));
                index.put("definition", rs.getString(3));
                index.put("unique", rs.getBoolean(4));
                index.put("primary", rs.getBoolean(5));
                list(r, "indexes").add(index);
            }
        }
        List<Map<String, Object>> schemas = new ArrayList<>();
        bySchema.forEach((name, tables) -> {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("name", name);
            schema.put("tables", tables);
            schemas.add(schema);
        });
        out.put("schemas", schemas);
        return out;
    }

    /** The database, who the console is connected as, where, and which Postgres. */
    private static Map<String, Object> connection(Connection c) throws SQLException {
        Map<String, Object> out = new LinkedHashMap<>();
        try (PreparedStatement s = c.prepareStatement(
                "select current_database(), current_user, current_setting('server_version'), current_schema()");
            ResultSet rs = s.executeQuery()) {
            rs.next();
            out.put("database", rs.getString(1));
            out.put("user", rs.getString(2));
            out.put("version", rs.getString(3).replaceFirst(" .*", ""));
            out.put("schema", rs.getString(4));
        }
        out.put("host", host(c.getMetaData().getURL()));
        return out;
    }

    /** host:port from a JDBC URL, without anything that could be a password. */
    static String host(String url) {
        if (url == null) {
            return null;
        }
        int start = url.indexOf("//");
        if (start < 0) {
            return null;
        }
        String rest = url.substring(start + 2);
        int end = rest.length();
        for (char stop : new char[] {'/', '?', ';'}) {
            int at = rest.indexOf(stop);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        String host = rest.substring(0, end);
        int at = host.lastIndexOf('@');
        return at >= 0 ? host.substring(at + 1) : host;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Map<String, Object> r, String key) {
        return (List<Object>) r.get(key);
    }

    private static List<String> columnNames(Map<Integer, String> names, Array numbers) throws SQLException {
        List<String> out = new ArrayList<>();
        if (numbers == null || names == null) {
            return out;
        }
        for (Object n : (Object[]) numbers.getArray()) {
            out.add(names.getOrDefault(((Number) n).intValue(), "?"));
        }
        return out;
    }

    /** One filter on a table page: a column, how it compares, and the value (none for the null checks). */
    record Filter(String column, String op, String value) {

        static final Set<String> OPS = Set.of("=", "<>", "<", "<=", ">", ">=", "contains", "starts", "null", "notnull");
    }

    /** A sort on a table page. */
    record Order(String column, boolean desc) {
    }

    /** What a table page asks for: which table, which rows and how they're ordered. */
    record TableRows(String schema, String table, int offset, int limit, List<Order> sort, List<Filter> filters) {

        static TableRows of(Map<?, ?> body, int maxRows) {
            if (!(body.get("schema") instanceof String schema) || !(body.get("table") instanceof String table)) {
                throw new HttpStatusException(400, "Send the table as {\"schema\": \"public\", \"table\": \"orders\"}.");
            }
            int offset = body.get("offset") instanceof Number n ? Math.max(0, n.intValue()) : 0;
            int limit = body.get("limit") instanceof Number n ? Math.clamp(n.intValue(), 1, maxRows) : Math.min(50, maxRows);
            List<Order> sort = new ArrayList<>();
            if (body.get("sort") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && m.get("column") instanceof String column) {
                        sort.add(new Order(column, Boolean.TRUE.equals(m.get("desc"))));
                    }
                }
            }
            List<Filter> filters = new ArrayList<>();
            if (body.get("filters") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m && m.get("column") instanceof String column && m.get("op") instanceof String op) {
                        if (!Filter.OPS.contains(op)) {
                            throw new HttpStatusException(400, "Unknown filter " + op + " on " + column + ". Use one of " + String.join(", ",
                                Filter.OPS.stream().sorted().toList()) + ".");
                        }
                        filters.add(new Filter(column, op, m.get("value") == null ? null : String.valueOf(m.get("value"))));
                    }
                }
            }
            return new TableRows(schema, table, offset, limit, sort, filters);
        }
    }

    /** The statement a table page runs and its parameters, built from names the catalog confirmed. */
    record Page(String sql, String count, List<String> params, List<String> key) {
    }

    /** A table as the catalog has it: its columns, primary key in order, kind, and the columns Postgres computes. */
    record TableInfo(List<String> columns, List<String> key, String kind, Set<String> computed) {

        boolean table() {
            return "r".equals(kind) || "p".equals(kind);
        }
    }

    /** Looks the table up in the catalog; a name it doesn't have is a 404 that says to refresh. */
    static TableInfo info(Connection c, String schema, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        Map<Integer, String> key = new java.util.TreeMap<>();
        Set<String> computed = new java.util.HashSet<>();
        String kind = null;
        try (PreparedStatement s = c.prepareStatement("""
                select a.attname, array_position(pk.indkey::int2[], a.attnum), c.relkind, a.attgenerated <> '' or a.attidentity = 'a'
                from pg_class c join pg_namespace n on n.oid = c.relnamespace
                join pg_attribute a on a.attrelid = c.oid and a.attnum > 0 and not a.attisdropped
                left join pg_index pk on pk.indrelid = c.oid and pk.indisprimary
                where n.nspname = ? and c.relname = ? and %s
                order by a.attnum""".formatted(KINDS))) {
            s.setString(1, schema);
            s.setString(2, table);
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    columns.add(rs.getString(1));
                    int at = rs.getInt(2);
                    if (!rs.wasNull()) {
                        key.put(at, rs.getString(1));
                    }
                    kind = rs.getString(3);
                    if (rs.getBoolean(4)) {
                        computed.add(rs.getString(1));
                    }
                }
            }
        }
        if (columns.isEmpty()) {
            throw new HttpStatusException(404, "There's no table or view " + schema + "." + table
                + ". It may have been dropped or renamed: refresh the schema.");
        }
        return new TableInfo(columns, List.copyOf(key.values()), kind, computed);
    }

    /** Checks the table and its columns against the catalog, then writes the page's SQL. */
    static Page page(Connection c, TableRows ask) throws SQLException {
        TableInfo info = info(c, ask.schema(), ask.table());
        List<String> columns = info.columns();
        String kind = info.kind();
        StringBuilder where = new StringBuilder();
        List<String> params = new ArrayList<>();
        for (Filter f : ask.filters()) {
            String col = known(columns, f.column(), ask);
            where.append(where.isEmpty() ? " where " : " and ");
            switch (f.op()) {
                case "null" -> where.append(col).append(" is null");
                case "notnull" -> where.append(col).append(" is not null");
                case "contains", "starts" -> {
                    where.append(col).append("::text ilike ?");
                    String v = f.value() == null ? "" : f.value().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
                    params.add(("contains".equals(f.op()) ? "%" : "") + v + "%");
                }
                default -> {
                    where.append(col).append(' ').append(f.op()).append(" ?");
                    params.add(f.value());
                }
            }
        }
        List<String> order = new ArrayList<>();
        List<String> sorted = new ArrayList<>();
        for (Order o : ask.sort()) {
            String col = known(columns, o.column(), ask);
            order.add(col + (o.desc() ? " desc" : ""));
            sorted.add(o.column());
        }
        // The key last, so a page always holds the same rows; without one, a table's physical order.
        List<String> keyColumns = info.key();
        for (String k : keyColumns) {
            if (!sorted.contains(k)) {
                order.add(quote(k));
            }
        }
        if (keyColumns.isEmpty() && ("r".equals(kind) || "p".equals(kind) || "m".equals(kind))) {
            order.add("ctid");
        }
        String from = quote(ask.schema()) + "." + quote(ask.table()) + where;
        String sql = "select * from " + from + (order.isEmpty() ? "" : " order by " + String.join(", ", order))
            + " limit " + ask.limit() + (ask.offset() > 0 ? " offset " + ask.offset() : "");
        String count = "select count(*) from (select 1 from " + from + " limit " + (COUNT_LIMIT + 1) + ") counted";
        return new Page(sql, count, params, keyColumns);
    }

    /**
     * One change to a row from a table tab (ADR 0074): an update or delete picks the row by its whole
     * primary key; an insert gives the values it has, and the rest take their defaults.
     */
    record Change(String schema, String table, String op, Map<String, Object> key, Map<String, Object> values) {

        static Change of(Map<?, ?> body) {
            if (!(body.get("schema") instanceof String schema) || !(body.get("table") instanceof String table)) {
                throw new HttpStatusException(400, "Send the table as {\"schema\": \"public\", \"table\": \"orders\"}.");
            }
            if (!(body.get("op") instanceof String op) || !Set.of("update", "insert", "delete").contains(op)) {
                throw new HttpStatusException(400, "Send \"op\": \"update\", \"insert\" or \"delete\".");
            }
            return new Change(schema, table, op, strings(body.get("key")), strings(body.get("values")));
        }

        private static Map<String, Object> strings(Object value) {
            Map<String, Object> out = new LinkedHashMap<>();
            if (value instanceof Map<?, ?> map) {
                map.forEach((k, v) -> out.put(String.valueOf(k), v));
            }
            return out;
        }
    }

    /** The statement a change runs: parameterised, built from names the catalog confirmed. */
    static Page edit(Connection c, Change change) throws SQLException {
        TableInfo info = info(c, change.schema(), change.table());
        String name = change.schema() + "." + change.table();
        if (!info.table()) {
            throw new HttpStatusException(409, name + " is a view, not a table, so its rows can't be changed here. Change the tables it reads.");
        }
        if (info.key().isEmpty() && !"insert".equals(change.op())) {
            throw new HttpStatusException(409, name + " has no primary key, so a row can't be picked out safely. Change it with SQL in a"
                + " query tab, or give the table a primary key.");
        }
        List<String> params = new ArrayList<>();
        String from = quote(change.schema()) + "." + quote(change.table());
        if (!"insert".equals(change.op()) && !change.key().keySet().equals(new java.util.HashSet<>(info.key()))) {
            throw new HttpStatusException(400, "Pick the row by its whole primary key: " + String.join(", ", info.key()) + ".");
        }
        String sql = switch (change.op()) {
            case "update" -> {
                if (change.values().isEmpty()) {
                    throw new HttpStatusException(400, "Send the columns to change in \"values\".");
                }
                List<String> set = new ArrayList<>();
                change.values().forEach((column, value) -> {
                    set.add(writable(info, column, name) + " = ?");
                    params.add(text(value));
                });
                yield "update " + from + " set " + String.join(", ", set) + where(info, change, params) + " returning *";
            }
            case "insert" -> {
                if (change.values().isEmpty()) {
                    yield "insert into " + from + " default values returning *";
                }
                List<String> names = new ArrayList<>();
                change.values().forEach((column, value) -> {
                    names.add(writable(info, column, name));
                    params.add(text(value));
                });
                yield "insert into " + from + " (" + String.join(", ", names) + ") values ("
                    + String.join(", ", java.util.Collections.nCopies(names.size(), "?")) + ") returning *";
            }
            default -> "delete from " + from + where(info, change, params);
        };
        return new Page(sql, null, params, info.key());
    }

    private static String where(TableInfo info, Change change, List<String> params) {
        List<String> parts = new ArrayList<>();
        for (String k : info.key()) {
            Object v = change.key().get(k);
            if (v == null) {
                throw new HttpStatusException(400, "The key column " + k + " can't be null: a primary key never is.");
            }
            parts.add(quote(k) + " = ?");
            params.add(text(v));
        }
        return " where " + String.join(" and ", parts);
    }

    private static String writable(TableInfo info, String column, String name) {
        if (!info.columns().contains(column)) {
            throw new HttpStatusException(400, name + " has no column " + column + ". Refresh the schema; it may have changed.");
        }
        if (info.computed().contains(column)) {
            throw new HttpStatusException(400, column + " is computed by Postgres (generated, or an identity that's always generated),"
                + " so it can't be set. Leave it out.");
        }
        return quote(column);
    }

    /** A value as text for an untyped parameter: JSON objects and arrays as JSON, the rest as they print. */
    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        return value instanceof Map<?, ?> || value instanceof List<?> ? dev.blackmarlin.core.json.Json.write(value) : String.valueOf(value);
    }

    private static String known(List<String> columns, String column, TableRows ask) {
        if (!columns.contains(column)) {
            throw new HttpStatusException(400, ask.schema() + "." + ask.table() + " has no column " + column
                + ". Refresh the schema; it may have changed.");
        }
        return quote(column);
    }

    /** An identifier in double quotes, as Postgres reads it whatever its case or characters. */
    static String quote(String name) {
        return '"' + name.replace("\"", "\"\"") + '"';
    }

    /** Binds the page's values untyped, so Postgres reads each as the type of the column it's compared with. */
    static void bind(PreparedStatement s, List<String> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            if (params.get(i) == null) {
                s.setNull(i + 1, Types.OTHER);
            } else {
                s.setObject(i + 1, params.get(i), Types.OTHER);
            }
        }
    }
}
