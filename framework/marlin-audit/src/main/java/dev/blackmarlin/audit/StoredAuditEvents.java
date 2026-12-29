package dev.blackmarlin.audit;

import dev.blackmarlin.core.audit.AuditContext;
import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.core.audit.AuditSink;
import dev.blackmarlin.data.Db;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Keeps Marlin's security events, such as sign-ins, role changes and denied requests, in
 * {@code marlin_audit_log} beside the other entries (ADR 0092). {@link AuditFeature} provides it
 * when {@code marlin.audit.events} is set.
 *
 * <p>An event is written on its own, outside the current transaction, so a failed sign-in stays
 * recorded when the request's transaction rolls back.
 */
public final class StoredAuditEvents implements AuditSink {

    private final Db db;
    private final AuditLog log;
    private final Set<String> actions;

    /**
     * @param actions the actions to keep, or empty for every one
     */
    public StoredAuditEvents(Db db, AuditLog log, Set<String> actions) {
        this.db = db;
        this.log = log;
        this.actions = Set.copyOf(actions);
    }

    @Override
    public void record(AuditEvent event) {
        if (!actions.isEmpty() && !actions.contains(event.action())) {
            return;
        }
        Map<String, Object> details = new LinkedHashMap<>(event.details());
        if (event.request() != null) {
            details.put("request", event.request());
        }
        if (event.ip() != null) {
            details.put("ip", event.ip());
        }
        String outcome = switch (event.outcome()) {
            case SUCCESS -> "ok";
            case FAILURE -> "failed";
            case DENIED -> "denied";
        };
        // Read on this thread: the tenant and the reason belong to the current work.
        String tenant = log.tenant();
        String reason = AuditContext.reason().orElse(null);
        Runnable write = () -> log.write(event.action(), null, event.target(), outcome, event.actor(), event.requestId(),
            tenant, details, reason);
        if (!db.inTransaction()) {
            write.run();
            return;
        }
        // A thread of its own isn't in the transaction, so the entry outlives a rollback.
        RuntimeException[] failure = new RuntimeException[1];
        Thread thread = Thread.ofVirtual().name("marlin-audit-event").start(() -> {
            try {
                write.run();
            } catch (RuntimeException e) {
                failure[0] = e;
            }
        });
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while storing the audit event " + event.summary(), e);
        }
        if (failure[0] != null) {
            throw failure[0];
        }
    }
}
