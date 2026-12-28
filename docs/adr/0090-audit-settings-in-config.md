# 0090. Auditing turned on in config, beside @Audited

**Status:** Proposed, before launch · **Date:** 2026-12-29 · **Builds on:** [0024](0024-typed-config-live-values-and-secrets.md), [0061](0061-audit-logs-on-data.md)

## Context
ADR 0061 planned `marlin.audit.enabled` and `marlin.audit.level`. Phase 1 made them annotations
instead, `@Audited` on a record or a `package-info.java`, because the processor writes each
table's SQL at build time and doesn't read `application.yml`.

Teams want both:
- **Developers** put `@Audited` on the tables the code must always audit, such as payments.
- **Operators** choose per environment: every table in staging while a feature is checked, a
  list in prod for an auditor, a level per table. Changing that shouldn't need a release.

Turning auditing off with one setting is also a way to stop recording evidence. Since nothing
fails, nobody would notice.

## Decision
- **Both ways stay.** `@Audited` and `@NotAudited` work as they do now. Config is a second way,
  and a developer uses either, or both:

  ```yaml
  marlin:
    audit:
      tables: all              # or [orders, payments]; default: none beyond @Audited
      level: advanced          # basic | advanced, for the tables config turns on
      levels:
        payments: advanced     # a level for one table
  ```

- **Config adds, and can't remove what the code says.** A table with `@Audited` is always
  audited, at least at its annotation's level. Config can audit more tables, or raise a level.
  `@NotAudited` columns and `@Encrypt` columns stay "changed only" in every case, since that
  protects secrets.
- **Off only outside prod.** `marlin.audit.enabled: false` turns everything off, `@Audited` too,
  for test or dev runs that want speed. In the prod profile it stops the app, and every startup
  logs which tables are audited and at what level.
- **Every variant is generated, in apps that audit.** When `db/schema.json` has
  `marlin_audit_log` (the app ran `marlin add audit`), each repository write gets its plain SQL,
  its basic audit SQL and its advanced audit SQL. Other apps' repositories stay exactly as they
  are, and naming tables in `marlin.audit.tables` there stops the app with `marlin add audit`. The repository picks one per table at startup into a final field,
  so a write costs what it costs today. The audit row itself costs what it does with
  `@Audited`: one more row in the same statement, and the before-values for advanced.
- **Checked at startup.** A table in `tables` or `levels` that no `@Table` record maps, or a
  level that isn't basic or advanced, stops the app and names the tables there are. Auditing
  any table without the `marlin_audit_log` table stops the app with `marlin add audit`, as the
  build does for `@Audited` today.
- **Not live.** The choice is made at startup. A config reload that changes it is refused and
  logged, so whether a write was audited never depends on timing.

## Not doing
- Turning off an `@Audited` table in prod by config. Remove the annotation in a reviewed change
  instead.
- Auditing SQL the processor doesn't write (`Db` calls), as in ADR 0061.

## Consequences
- Repositories carry up to three SQL strings per write. They're constants, so the cost is class
  size, not time.
- The schema check for audited tables moves partly to startup, for tables only config names.
- The Dev UI's audit section (ADR 0061, phase 2) shows which tables are audited and why: the
  annotation, or config.
