package dev.blackmarlin.audit;

import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.data.Columns;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Page;
import dev.blackmarlin.data.PageRequest;
import dev.blackmarlin.data.Tenants;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the history the generated repositories write for {@code @Audited} tables (ADR 0061),
 * newest first. Inside a tenant's request, only that tenant's entries.
 *
 * <pre>{@code
 * Page<AuditEntry> history = auditLog.ofRow("payments", payment.id(), PageRequest.of(0, 20));
 * }</pre>
 */
public final class AuditLog {

    private static final String COLUMNS = "id, at, actor, tenant, request_id, table_name, row_id, action, changes, outcome";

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

    /** One row's history: every change to the row of {@code table} with this id. */
    public Page<AuditEntry> ofRow(String table, Object id, PageRequest page) {
        return find("table_name = ? and row_id = ?", page, table, String.valueOf(id));
    }

    /** What one caller changed, by their principal's subject. */
    public Page<AuditEntry> byActor(String actor, PageRequest page) {
        return find("actor = ?", page, actor);
    }

    /** Every change from {@code from}, inclusive, to {@code to}, exclusive. */
    public Page<AuditEntry> between(Instant from, Instant to, PageRequest page) {
        return find("at >= ? and at < ?", page, from, to);
    }

    /** Every change made while serving one request, oldest first. */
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
        return new AuditEntry(row.getLong("id"), Columns.instant(row, "at"), row.getString("actor"), row.getString("tenant"),
            row.getString("request_id"), row.getString("table_name"), row.getString("row_id"), row.getString("action"),
            changes == null ? Map.of() : (Map<String, Object>) Json.parse(changes), row.getString("outcome"));
    }
}
