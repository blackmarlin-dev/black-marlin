package dev.blackmarlin.audit;

import java.time.Instant;
import java.util.Map;

/**
 * One change to an {@code @Audited} table, as {@link AuditLog} reads it from
 * {@code marlin_audit_log}.
 *
 * @param id        the entry's number, in the order entries were written
 * @param at        the database's clock when the change's transaction started
 * @param actor     the signed-in caller's subject, or null outside a request or without one
 * @param tenant    the row's tenant, for {@code @TenantId} tables
 * @param requestId the request's id, as in the access log
 * @param table     the table
 * @param rowId     the row's id as text
 * @param action    insert, update, delete or restore
 * @param changes   for advanced entries, each column's value before and after, by component:
 *                  {@code {"status": {"before": "open", "after": "paid"}}}, with "changed" for
 *                  {@code @Encrypt} and {@code @NotAudited} columns; empty for basic entries
 * @param outcome   ok, or failed for an attempt whose transaction rolled back
 */
public record AuditEntry(long id, Instant at, String actor, String tenant, String requestId, String table, String rowId,
                         String action, Map<String, Object> changes, String outcome) {

    public AuditEntry {
        changes = changes == null ? Map.of() : Map.copyOf(changes);
    }
}
