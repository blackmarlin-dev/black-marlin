package dev.blackmarlin.audit;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Columns;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Repositories;
import dev.blackmarlin.data.Tenants;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The audit log in {@code marlin_audit_log}: reads the history the generated repositories write
 * for audited tables (ADR 0061), newest first, and writes the entries the app chooses (ADR 0092).
 * Inside a tenant's request, only that tenant's entries are read.
 *
 * <pre>{@code
 * Page<AuditEntry> history = auditLog.ofRow("payments", payment.id(), PageRequest.of(0, 20));
 * auditLog.record("order.refunded", "orders", order.id(), Map.of("amount", amount));
 * }</pre>
 */
public final class AuditLog {

    private static final String COLUMNS = "id, at, actor, tenant, request_id, table_name, row_id, action, changes, outcome,"
        + " details, reason";
    private static final java.util.regex.Pattern ACTION = java.util.regex.Pattern.compile("[A-Za-z][\\w-]*(\\.[A-Za-z][\\w-]*)+");

    private final Db db;
    private final Tenants tenants;

    /** The history in {@code db}, for an app without tenants. */
    public AuditLog(Db db) {
        this(db, null);
    }

    /**
     * The history in {@code db}; inside a tenant's request, only that tenant's entries.
     *
     * @param tenants the app's tenants, or null
     */
    public AuditLog(Db db, Tenants tenants) {
        this.db = db;
        this.tenants = tenants;
    }

    /**
     * Writes an entry about one row, such as a refund approved. {@code at}, the caller, the
     * tenant, the request and the {@link dev.blackmarlin.core.audit.AuditContext} reason are
     * filled in. Inside a transaction the entry is written in it, so it's undone with the work it
     * describes; outside one it's written on its own.
     *
     * @param action  what happened, as {@code area.verb}, such as {@code order.refunded}
     * @param table   the table the row is in
     * @param id      the row's id
     * @param details more about it, stored as JSON; never passwords, tokens, keys or
     *                {@code @Encrypt} values
     */
    public void record(String action, String table, Object id, Map<String, ?> details) {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("auditLog.record(\"" + action + "\", table, id, details) needs the row's table."
                + " For an entry about no row, call auditLog.record(\"" + action + "\", details).");
        }
        if (id == null) {
            throw new IllegalArgumentException("auditLog.record(\"" + action + "\", \"" + table + "\", id, details) has a null"
                + " id. Pass the row's id, or call auditLog.record(\"" + action + "\", details) for an entry about no row.");
        }
        Object[] who = Repositories.audited();
        write(action, table, String.valueOf(id), "ok", (String) who[0], (String) who[1], tenant(), details, (String) who[2]);
    }

    /**
     * Writes an entry about no row, such as a report exported; otherwise as
     * {@link #record(String, String, Object, Map)}.
     *
     * @param action  what happened, as {@code area.verb}, such as {@code report.exported}
     * @param details more about it, stored as JSON
     */
    public void record(String action, Map<String, ?> details) {
        Object[] who = Repositories.audited();
        write(action, null, null, "ok", (String) who[0], (String) who[1], tenant(), details, (String) who[2]);
    }

    /** Writes one entry with every value given; the events sink and {@code record} share it. */
    void write(String action, String table, String rowId, String outcome, String actor, String requestId, String tenant,
               Map<String, ?> details, String reason) {
        if (action == null || !ACTION.matcher(action).matches()) {
            throw new IllegalArgumentException("Audit action '" + action + "' isn't area.verb. Name it as what happened to"
                + " what, such as order.refunded or report.exported; reports group entries by it.");
        }
        db.update("insert into marlin_audit_log (actor, tenant, request_id, table_name, row_id, action, outcome, details,"
                + " reason) values (?::text, ?::text, ?::text, ?::text, ?::text, ?::text, ?::text, ?::jsonb, ?::text)",
            actor, tenant, requestId, table, rowId, action, outcome,
            details == null || details.isEmpty() ? null : Json.write(details), reason);
    }

    /** The current tenant, or null without tenants, across tenants, or when no tenant is known. */
    String tenant() {
        return tenants == null || !tenants.known() ? null : tenants.scope();
    }

    /** Every entry with this action, such as every {@code order.refunded}. */
    public Page<AuditEntry> ofAction(String action, PageRequest page) {
        return find("action = ?", page, action);
    }

    /** One row's history: every change to the row of {@code table} with this id. */
    public Page<AuditEntry> ofRow(String table, Object id, PageRequest page) {
        return find("table_name = ? and row_id = ?", page, table, String.valueOf(id));
    }

    /** What one caller did, by their principal's subject. */
    public Page<AuditEntry> byActor(String actor, PageRequest page) {
        return find("actor = ?", page, actor);
    }

    /** Every entry from {@code from}, inclusive, to {@code to}, exclusive. */
    public Page<AuditEntry> between(Instant from, Instant to, PageRequest page) {
        return find("at >= ? and at < ?", page, from, to);
    }

    /** Every entry written while serving one request, oldest first. */
    public List<AuditEntry> ofRequest(String requestId) {
        List<Object> params = new ArrayList<>(List.of(requestId));
        String where = scoped("request_id = ?", params);
        return db.query("select " + COLUMNS + " from marlin_audit_log where " + where + " order by id", AuditLog::entry,
            params.toArray());
    }

    private Page<AuditEntry> find(String condition, PageRequest page, Object... values) {
        List<Object> params = new ArrayList<>(List.of(values));
        String where = scoped(condition, params);
        long total = db.queryOne("select count(*) from marlin_audit_log where " + where, row -> row.getLong(1), params.toArray())
            .orElseThrow();
        params.add(page.size());
        params.add(page.offset());
        List<AuditEntry> items = db.query("select " + COLUMNS + " from marlin_audit_log where " + where
            + " order by id desc limit ? offset ?", AuditLog::entry, params.toArray());
        return new Page<>(items, page.page(), page.size(), total);
    }

    /** The condition, limited to the current tenant inside a tenant's work. */
    private String scoped(String condition, List<Object> params) {
        String tenant = tenants == null ? null : tenants.scope();
        if (tenant == null) {
            return condition;
        }
        params.add(tenant);
        return condition + " and tenant = ?";
    }

    @SuppressWarnings("unchecked")
    private static AuditEntry entry(ResultSet row) throws SQLException {
        String changes = row.getString("changes");
        String details = row.getString("details");
        return new AuditEntry(row.getLong("id"), Columns.instant(row, "at"), row.getString("actor"), row.getString("tenant"),
            row.getString("request_id"), row.getString("table_name"), row.getString("row_id"), row.getString("action"),
            changes == null ? Map.of() : (Map<String, Object>) Json.parse(changes), row.getString("outcome"),
            details == null ? Map.of() : (Map<String, Object>) Json.parse(details), row.getString("reason"));
    }
}
