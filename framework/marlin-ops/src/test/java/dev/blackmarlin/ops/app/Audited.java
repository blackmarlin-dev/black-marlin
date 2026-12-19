package dev.blackmarlin.ops.app;

import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.core.audit.AuditSink;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps audit events so tests can see the ops actions were recorded. */
public class Audited implements AuditSink {

    public final List<AuditEvent> events = new CopyOnWriteArrayList<>();

    @Override
    public void record(AuditEvent event) {
        events.add(event);
    }
}
