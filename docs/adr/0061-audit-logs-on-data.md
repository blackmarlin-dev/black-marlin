# 0061. Audit logs on data

**Status:** Proposed, after launch · **Date:** 2026-12-24 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0025](0025-encrypted-columns-and-masked-values.md)

## Context
Regulated apps must answer "who changed this, when, and what was it before?" Marlin has
`@CreatedBy`, `@UpdatedBy`, `@CreatedAt` and `@UpdatedAt`, which keep only the latest change on
the row itself. It also has `Audit` events for security actions, such as sign-ins and denied
requests. There's no history of changes to data.

Teams usually add database triggers. A trigger doesn't know the caller, the tenant or the
request, so it records "the app's database user changed this". Other teams write history by
hand, and miss bulk updates and failed attempts.

## Decision
- **Off by default.** `marlin add audit` writes the `marlin_audit_log` migration. Recording is
  turned on for one table with `@Audited` on its record, or for every table with
  `marlin.audit.enabled: true`. `@NotAudited` leaves out a table or a column.
- **Two levels,** `marlin.audit.level`, which `@Audited(level = ...)` can override per table:
  - `basic`: who, when, tenant, request id, table, row id and action (insert, update or delete);
  - `advanced`: basic, plus each changed column's value before and after, and the outcome. Failed
    attempts are recorded too, after their transaction rolls back.
- **Written with the change.** The generated repository code adds the audit row in the same
  transaction, so a change is never kept without its entry, or the reverse. On an update, the
  before-values and the update come in one round trip: a `SELECT ... FOR UPDATE` in a CTE with
  the `UPDATE`. The time is the database's clock.
- **Secrets stay secret.** `@Encrypt` columns and `@NotAudited` columns are recorded as
  "changed", never with their values.
- **Bulk writes.** An `@Query` update or delete gets one entry for the statement, with its
  parameters and the number of rows, rather than one entry per row.
- **Reading.** `AuditLog` finds history by row, by actor or by time, paged. A Dev UI section shows
  the history of a row. `marlin.audit.retention` deletes old entries.
- **Optional tamper evidence.** `marlin.audit.chain: true` stores each entry's hash with the
  previous entry's hash, and `AuditLog.verify()` reports the first broken link.
- MongoDB documents follow later, through the same API.

## Not doing
- Database triggers: they can't see the caller.
- Recording reads. Read access belongs in the access log and `Audit` events.

## Consequences
- "Who changed what, when, and what was it before" becomes `marlin add audit` and one setting.
- Writes to audited tables cost an extra row each, and with `advanced`, the before-values read in
  the same round trip. Apps that don't turn auditing on pay nothing.
- It is the first ADR to build after launch.
