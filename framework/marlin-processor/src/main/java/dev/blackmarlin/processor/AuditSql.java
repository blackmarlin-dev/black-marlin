package dev.blackmarlin.processor;

import java.util.ArrayList;
import java.util.List;

/**
 * The SQL of writes to an {@code @Audited} table (ADR 0061): the write as a CTE, and its
 * {@code marlin_audit_log} entries inserted from what it returns, in one statement. A single
 * statement is atomic, so a change is never kept without its entry, or the reverse, with or
 * without a transaction. The entry's own parameters, who, which request and why, come last, so
 * the write keeps its parameters in order ({@code Repositories.audited} appends them).
 *
 * @param table   the audited table
 * @param id      its id column
 * @param tenant  its tenant column, or null
 * @param advanced whether entries hold the columns' values before and after
 * @param columns the columns an advanced entry describes
 */
record AuditSql(String table, String id, String tenant, boolean advanced, List<Column> columns) {

    static final String LOG = "marlin_audit_log";
    private static final String CHANGED = "marlin_changed";
    /** jsonb_build_object takes at most 100 arguments; larger tables join several with ||. */
    private static final int PAIRS_PER_CALL = 40;

    /**
     * One column an entry describes.
     *
     * @param name   the record component, the key in {@code changes}
     * @param column the column
     * @param secret {@code @Encrypt} or {@code @NotAudited}: recorded as "changed", never its values
     * @param compared what tells whether it changed: the column, a searchable {@code @Encrypt}
     *               column's blind index, or null for an {@code @Encrypt} column without one, which
     *               is encrypted afresh on every write, so it's listed whenever it's written
     */
    record Column(String name, String column, boolean secret, String compared) {
    }

    /** {@code insert ... returning columns}, with an entry per row inserted. */
    String insert(String sql, String returned) {
        return "with " + CHANGED + " as (" + sql + ")" + insertLog(returned);
    }

    /** What follows {@code with marlin_changed as (<insert>)}, for inserts built at runtime. */
    String insertLog(String returned) {
        return log("'insert'", advanced ? values("after") : "null", "") + " select " + returned + " from " + CHANGED;
    }

    /**
     * {@code update table set sets where ...}: an advanced entry reads the row's values before the
     * change in the same statement, from a subquery that locks it, so a change between the read and
     * the write can't make them wrong. The subquery takes the update's own condition, so the
     * parameters stay in order.
     */
    String update(String sets, String where, String returned) {
        if (!advanced) {
            return "with " + CHANGED + " as (update " + table + " set " + sets + where + " returning " + returned + ")"
                + log("'update'", "null", "") + " select " + returned + " from " + CHANGED;
        }
        return "with " + CHANGED + " as (update " + table + " set " + sets + " from (select to_jsonb(marlin_row) as marlin_before,"
            + " marlin_row." + id + " as marlin_id from " + table + " marlin_row" + where + " for update) marlin_old where "
            + table + "." + id + " = marlin_old.marlin_id returning " + returned + ", marlin_old.marlin_before)"
            + log("'update'", differences(CHANGED + ".marlin_before"), "") + " select " + returned + " from " + CHANGED;
    }

    /**
     * {@code insert into table as existing ... on conflict ... do update ... returning columns},
     * with an entry saying which it did. An advanced
     * entry reads the row before the statement from {@code marlin_prior}, which takes the id as its
     * parameter, first; the caller locks the row beforehand, in the same transaction.
     */
    String upsert(String sql, String returned) {
        String prior = advanced ? "marlin_prior as (select to_jsonb(marlin_row) as marlin_before from " + table
            + " marlin_row where " + id + " = ?), " : "";
        String inserted = CHANGED + ".marlin_inserted";
        String changes = advanced ? "case when " + inserted + " then " + values("after") + " else "
            + differences("marlin_prior.marlin_before") + " end" : "null";
        return "with " + prior + CHANGED + " as (" + sql + ", (existing.xmax = 0) as marlin_inserted)"
            + log("case when " + inserted + " then 'insert' else 'update' end", changes,
                advanced ? " left join marlin_prior on true" : "")
            + " select " + returned + " from " + CHANGED;
    }

    /** The row lock taken before an advanced upsert, by id. */
    String lock() {
        return "select 1 from " + table + " where " + id + " = ? for update";
    }

    /**
     * A statement that deletes rows, marks them deleted or restores them, without RETURNING: an
     * entry per row, and the number of rows.
     *
     * @param action insert, update, delete or restore
     */
    String rows(String sql, String action) {
        String changes = advanced && action.equals("delete") ? values("before") : "null";
        return "with " + CHANGED + " as (" + sql + " returning *)" + log("'" + action + "'", changes, "")
            + " select count(*) from " + CHANGED;
    }

    /**
     * What follows {@code with marlin_changed as (<write> returning *)} for the query builders'
     * writes, with {@code {action}} for the action: an entry per row, without values.
     */
    String rowsLog() {
        return log("'{action}'", "null", "") + " select count(*) from " + CHANGED;
    }

    /**
     * The action of an {@code @Query} write to this table, from its first words: insert, update or
     * delete; null for SQL that writes another table or starts otherwise.
     */
    String action(String sql) {
        String name = java.util.regex.Pattern.quote(table.toLowerCase(java.util.Locale.ROOT));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?is)^\\s*(insert\\s+into|update|delete\\s+from)\\s+"
            + name + "(?![\\w.])").matcher(sql.toLowerCase(java.util.Locale.ROOT));
        return m.find() ? m.group(1).split("\\s+")[0] : null;
    }

    /** {@code , marlin_logged as (insert into marlin_audit_log ... select ... from marlin_changed)}. */
    private String log(String action, String changes, String join) {
        return ", marlin_logged as (insert into " + LOG + " (actor, tenant, request_id, table_name, row_id, action, changes,"
            + " reason) select ?::text, " + (tenant == null ? "null" : CHANGED + "." + tenant + "::text") + ", ?::text, "
            + literal(table) + ", " + CHANGED + "." + id + "::text, " + action + ", " + changes + ", ?::text from " + CHANGED
            + join + ")";
    }

    /** Every column's value, as {@code {"name": {"after": value}}} (or "before"). */
    private String values(String side) {
        List<String> pairs = new ArrayList<>();
        for (Column c : columns) {
            pairs.add(literal(c.name()) + ", " + (c.secret() ? "to_jsonb('changed'::text)"
                : "jsonb_build_object('" + side + "', to_jsonb(" + CHANGED + "." + c.column() + "))"));
        }
        return objects(pairs);
    }

    /**
     * The columns whose values changed, as {@code {"name": {"before": a, "after": b}}}, from the
     * row before the change as jsonb ({@code before}).
     */
    private String differences(String before) {
        if (columns.isEmpty()) {
            return "'{}'::jsonb";
        }
        List<String> parts = new ArrayList<>();
        for (Column c : columns) {
            if (c.compared() == null) {
                parts.add("jsonb_build_object(" + literal(c.name()) + ", to_jsonb('changed'::text))");
                continue;
            }
            String was = "(" + before + " -> " + literal(c.compared()) + ")";
            String now = "to_jsonb(" + CHANGED + "." + c.compared() + ")";
            String entry = c.secret() ? "to_jsonb('changed'::text)" : "jsonb_build_object('before', " + was + ", 'after', " + now + ")";
            parts.add("(case when " + was + " is distinct from " + now + " then jsonb_build_object(" + literal(c.name()) + ", "
                + entry + ") else '{}'::jsonb end)");
        }
        return String.join(" || ", parts);
    }

    private static String objects(List<String> pairs) {
        if (pairs.isEmpty()) {
            return "'{}'::jsonb";
        }
        List<String> calls = new ArrayList<>();
        for (int from = 0; from < pairs.size(); from += PAIRS_PER_CALL) {
            calls.add("jsonb_build_object(" + String.join(", ", pairs.subList(from, Math.min(pairs.size(), from + PAIRS_PER_CALL)))
                + ")");
        }
        return String.join(" || ", calls);
    }

    private static String literal(String text) {
        return "'" + text.replace("'", "''") + "'";
    }
}
