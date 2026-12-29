package dev.blackmarlin.audit;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One entry in {@code marlin_audit_log}, as {@link AuditLog} reads it: a change to an audited
 * table, an entry the app wrote with {@link AuditLog#record}, or a stored security event.
 *
 * @param id        the entry's number, in the order entries were written
 * @param at        the database's clock when the entry's transaction started
 * @param actor     the signed-in caller's subject, or null outside a request or without one
 * @param tenant    the row's tenant, for {@code @TenantId} tables, or the current tenant for an
 *                  app entry
 * @param requestId the request's id, as in the access log
 * @param table     the table, or null for an entry about no table
 * @param rowId     the row's id as text, or null
 * @param action    insert, update, delete or restore for a change; {@code area.verb}, such as
 *                  {@code order.refunded}, for an app entry or an event
 * @param changes   for advanced entries, each column's value before and after, by component:
 *                  {@code {"status": {"before": "open", "after": "paid"}}}, with "changed" for
 *                  {@code @Encrypt} and {@code @NotAudited} columns; empty otherwise
 * @param outcome   ok; failed for an attempt that didn't work, or denied for one a rule refused
 * @param details   an app entry's or an event's values; empty for changes
 * @param reason    why, from {@code AuditContext.because}, or null
 */
public record AuditEntry(long id, Instant at, String actor, String tenant, String requestId, String table, String rowId,
                         String action, Map<String, Object> changes, String outcome, Map<String, Object> details,
                         String reason) {

    public AuditEntry {
        changes = changes == null ? Map.of() : Map.copyOf(changes);
        details = details == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }
}
