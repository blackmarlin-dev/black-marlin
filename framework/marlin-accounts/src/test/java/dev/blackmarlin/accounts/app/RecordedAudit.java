package dev.blackmarlin.accounts.app;

import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.core.audit.AuditSink;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps every audit event, for tests to check. */
public final class RecordedAudit implements AuditSink {

    public final List<AuditEvent> events = new CopyOnWriteArrayList<>();

    @Override
    public void record(AuditEvent event) {
        events.add(event);
    }

    /** The events about {@code target}, in order. */
    public List<AuditEvent> about(String target) {
        return events.stream().filter(e -> target.equals(e.target())).toList();
    }
}
