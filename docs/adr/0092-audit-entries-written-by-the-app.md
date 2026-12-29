# 0092. Audit entries the app writes itself, beside the automatic ones

**Status:** Proposed, before launch · **Date:** 2026-12-29 · **Builds on:** [0061](0061-audit-logs-on-data.md), [0090](0090-audit-settings-in-config.md)

## Context
`marlin_audit_log` holds the changes the generated repositories make to audited tables (ADR
0061, ADR 0090). Many things an auditor asks about aren't one row's change: a refund approved, a
report exported, an account's data downloaded, a role granted by support.

Core already has `Audit.success(action, target, details)`, with `failure` and `denied`. Marlin's
own modules call it for sign-ins, denied requests, rate limits and role changes. Those events go
to the `dev.blackmarlin.audit` log and to the app's `AuditSink` providers, but nothing keeps them
in the database, and the docs don't describe the API. An app that wants them stored writes its
own table, without the caller, tenant and request that the automatic entries carry.

## Decision

### AE1. `auditLog.record(...)`
marlin-audit's `AuditLog` writes an entry the app chooses:

```java
auditLog.record("order.refunded", "orders", order.id(),
    Map.of("amount", amount.toString(), "reason", reason));
```

- The action is `area.verb`, as with `Audit`. The table and row are optional, for events about
  no row, such as `report.exported`.
- `at`, `actor`, `tenant` and `request_id` are filled as for automatic entries.
- Inside a transaction the entry is written in it, so a rolled-back refund leaves no "refunded"
  entry. Outside one it's written on its own.
- Values are stored as JSON in a new `details` column. `@Encrypt` values never belong there, and
  the docs say so as `Audit`'s do.

### AE2. One table
App entries go in `marlin_audit_log`, not a table of their own. "What did this person do in this
request" then shows the row changes and the events together, and `byActor`, `ofRequest`,
`between` and `marlin.audit.chain` cover both. A new migration, added by `marlin add audit` and
by `marlin db sync` for apps that already have the table, adds `details` and lets `table_name`
be null. The applied migration isn't edited.

### AE3. A reason for the request
`AuditContext` holds what's true for the rest of the request or transaction:

```java
auditContext.because("support ticket 4411");
```

Every entry written after it, automatic or by `record`, carries the reason. Auditors ask why
something changed as often as what changed.

### AE4. Marlin's own events, by choice
`marlin.audit.events: table` also stores the events `Audit` records (sign-ins, role changes,
denied requests) through an `AuditSink` that marlin-audit provides. It stays off by default,
since denied requests can come in great numbers during an attack. `marlin.audit.events.actions`
narrows it to a list, such as `[account.sign-in, account.roles-changed]`.

### AE5. Tests and docs
`record` writes in tests as in production, so tests read entries with `AuditLog`. The audit logs
page gains a section on writing entries, the reason, and the existing `Audit` API.

## Not doing
- A second table for app entries.
- Free-form text entries without an action. The action is what reports group by.
- Reading the request body or arguments into entries by itself. The app chooses what's
  recorded.

## Consequences
- One history for an auditor, from the code and from the data.
- `marlin_audit_log` grows a column and its first follow-up migration, which `marlin db sync`
  and the schema checks must handle for apps created before it.
- `Audit` becomes documented API, so its method names are kept stable from here.
