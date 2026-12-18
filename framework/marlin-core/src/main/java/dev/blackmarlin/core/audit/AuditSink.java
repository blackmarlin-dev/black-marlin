package dev.blackmarlin.core.audit;

/**
 * Receives every {@link AuditEvent}, such as to keep them in a database table or send them to a
 * SIEM. Provide one from a module and the app uses it, next to the audit log. Sinks run on the
 * request's thread, so a slow destination should queue events; an exception from a sink is
 * logged and doesn't fail the request.
 */
@FunctionalInterface
public interface AuditSink {

    void record(AuditEvent event);
}
