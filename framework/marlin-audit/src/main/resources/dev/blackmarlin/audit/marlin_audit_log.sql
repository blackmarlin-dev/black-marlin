-- The audit log, for marlin-audit. The generated repositories write an entry in the same
-- statement as each change to an audited table (ADR 0061); auditLog.record writes the app's own
-- entries, and marlin.audit.events Marlin's security events (ADR 0092). AuditLog reads them.

create table marlin_audit_log (
    id bigint generated always as identity primary key,
    -- The database's clock, when the change's transaction started.
    at timestamp with time zone not null default now(),
    -- The signed-in caller's subject, or null outside a request or without one.
    actor text,
    -- The row's tenant, for @TenantId tables.
    tenant text,
    -- The request's id, as in the access log and the X-Request-Id header.
    request_id text,
    -- The table changed, or the one an app entry names; null for an entry about no table.
    table_name text,
    -- The row's @Id as text; null for an entry about a whole statement or about no row.
    row_id text,
    -- insert, update, delete or restore for a change; area.verb, such as order.refunded, for an
    -- app entry or an event.
    action text not null,
    -- Advanced entries: each column's value before and after, as {"name": {"before": .., "after": ..}};
    -- @Encrypt and @NotAudited columns as "changed".
    changes jsonb,
    -- ok; failed for an attempt that didn't work, or denied for one a rule refused.
    outcome text not null default 'ok',
    -- An app entry's or an event's values, as a JSON object.
    details jsonb,
    -- Why the change was made, from AuditContext.because.
    reason text,
    -- An entry about a whole statement: its parameters and how many rows it changed.
    parameters jsonb,
    row_count bigint,
    -- With marlin.audit.chain: this entry's hash, which covers the previous entry's.
    hash bytea
);

create index marlin_audit_log_row on marlin_audit_log (table_name, row_id, id);
create index marlin_audit_log_actor on marlin_audit_log (actor, id);
create index marlin_audit_log_at on marlin_audit_log (at);
create index marlin_audit_log_action on marlin_audit_log (action, id);
