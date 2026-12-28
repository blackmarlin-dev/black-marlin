# 0061. Audit logs on data

**Status:** In progress: phase 1 of 3 built · **Date:** 2026-12-24 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0025](0025-encrypted-columns-and-masked-values.md)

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

## Phases

1. **Recording and reading** (built): `@Audited` and `@NotAudited`, basic and advanced entries
   written in the same statement as every generated write, `AuditLog`, `marlin add audit` and
   the schema check.
2. **Failures and upkeep:** failed attempts recorded after their transaction rolls back,
   `marlin.audit.retention`, and a row's history in the Dev UI.
3. **Tamper evidence and MongoDB:** `marlin.audit.chain` with `AuditLog.verify()`, and documents
   through the same API.

## Phase 1 as built (2026-12-28)

- **Switches are annotations, not configuration.** The processor writes each table's SQL, and
  it doesn't read `application.yml`, so `marlin.audit.enabled` and `marlin.audit.level` became
  `@Audited` on a `package-info.java` (every table in that package and below) and
  `@Audited(level = ...)`. A record's own `@Audited` wins, and `@NotAudited` on a record leaves
  it out. `@NotAudited` on a component of a table that isn't audited fails the build, as does
  `@Audited` with `@NotAudited`. ADR 0090 brought the settings back beside the annotations:
  `marlin.audit.tables`, `level` and `levels`, chosen at startup.
- **One statement.** Each write is a CTE (`with marlin_changed as (<write> returning ...)`)
  followed by the `insert into marlin_audit_log ... select ... from marlin_changed`, so the entry
  and the change are atomic with or without a transaction. Who and which request are the last
  two parameters (`Repositories.audited`), so the write keeps its parameters in order.
- **Before-values.** An advanced update moves its condition into a locking subquery in the
  UPDATE's `FROM` (`select to_jsonb(row) ... for update`), which keeps the parameter order and
  reads the row it changes. An advanced `upsert` locks the row first, in a transaction, then
  reads it in the statement, and says whether it inserted or updated (`xmax = 0`).
- **Per-row entries instead of statement entries.** Derived deletes, `@Query` writes whose SQL
  starts with `insert into`, `update` or `delete from` the entity's table, and the query
  builder's `update()` and `select().delete()` write an entry per row they change, from
  `returning *`. The builders' entries have no values. SQL for other tables, and SQL run with
  `Db`, isn't recorded.
- **Changes** are keyed by component: `{"status": {"before": "open", "after": "paid"}}`, only
  the changed columns on update. Id, version, `@UpdatedAt`, `@UpdatedBy`, tenant and
  `@DeletedAt` columns aren't listed. `@Encrypt` columns are encrypted afresh on every write, so
  one without a blind index is listed as "changed" whenever written; a searchable one is
  compared through its blind index.
- **Actions:** insert, update, delete (soft deletes too) and restore. `tenant` is the row's
  `@TenantId` column; `actor` is null outside requests and on `@Public` routes, as for
  `@CreatedBy`.
- **The table** has the columns phases 2 and 3 need (`outcome`, `parameters`, `row_count`,
  `hash`), so their migrations won't change it.
- **marlin-audit** holds `AuditLog`, `AuditEntry` and the migration; the annotations and the
  runtime helper are in marlin-data, which generated repositories already use. `AuditLog`
  follows `Tenants` as repositories do: a tenant's request reads only its entries.
- Tests: `AuditedTest` in the processor (generated SQL and each build error) and in
  `tests/data` (every write on Postgres, tenants, the request id, the query builders and soft
  deletes).
