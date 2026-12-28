---
title: Audit logs
---

# Audit logs

Regulated apps have to answer "who changed this, when, and what was it before?". `@CreatedBy`
and `@UpdatedAt` keep only the latest change on the row. `@Audited` keeps every change in
`marlin_audit_log`, written in the same statement as the change, so a change is never kept
without its entry, or the reverse:

```bash
marlin add audit
```

That writes the `marlin_audit_log` migration and `audit/AuditModule`, which provides `AuditLog`.
Then mark the tables to record:

```java
@Audited(level = Audited.Level.ADVANCED)
@Table("payments")
public record Payment(@Id UUID id, String status, BigDecimal amount,
                      @Encrypt String card, @NotAudited String note,
                      @Version long version) {
}
```

Auditing is off until a table has `@Audited`, or until config names it (see
[choosing tables in config](#choosing-tables-in-config)). Tables that neither audits run the
same SQL as before.

## What an entry holds

| Column | What it holds |
| --- | --- |
| `at` | The database's clock when the change's transaction started |
| `actor` | The signed-in caller's subject; null outside a request and on `@Public` routes |
| `tenant` | The row's tenant, for `@TenantId` tables |
| `request_id` | The request's id, as in the access log |
| `table_name`, `row_id` | The table and the row's `@Id` |
| `action` | `insert`, `update`, `delete` or `restore` |
| `changes` | Advanced entries: the values before and after, as JSON |

A soft delete (`@DeletedAt`) is a `delete`, and `restoreById` a `restore`.

## Basic and advanced

`@Audited` alone is basic: who, when and what row, without values. `level = ADVANCED` adds the
values. An insert lists every column's value after, a delete every value before, and an update
only the columns it changed:

```json
{"status": {"before": "open", "after": "paid"}}
```

`@Id`, `@Version`, `@UpdatedAt`, `@UpdatedBy`, `@TenantId` and `@DeletedAt` columns aren't
listed: the entry already says who, when and which row. An update that changes nothing still
leaves an entry, with `{}`.

An advanced update reads the row's values before the change in the same statement, from a
subquery that locks the row (`SELECT ... FOR UPDATE`), so a change between the read and the
write can't make them wrong. An advanced `upsert` locks the row first, in a transaction.

## Which writes are recorded

- `insert`, `insertAll`, `update`, `upsert`, `deleteById`, `restoreById` and `purgeById`;
- derived deletes, such as `deleteByStatus`;
- `@Query` writes to the table itself, such as `update payments set ...`, with an entry per row
  they change;
- the [query builder](query-builder.md)'s `update()` and `select().delete()`, with an entry per
  row, without values.

SQL run with `Db` directly, and `@Query` writes to other tables, aren't recorded.

## Every table at once

`@Audited` on a `package-info.java` covers every `@Table` record in that package and the
packages under it. On the base package, that's the whole app:

```java
@Audited
package com.acme.shop;

import dev.blackmarlin.data.Audited;
```

A record's own `@Audited` wins over the package's, and `@NotAudited` on a record leaves it out.

## Choosing tables in config

`@Audited` is for the tables the code must always audit, such as payments. Config can audit
more, per environment, without a release:

```yaml
marlin:
  audit:
    tables: [orders, refunds]   # or all
    level: basic                # basic or advanced, for the tables listed
    levels:
      refunds: advanced         # a level for one table, which also audits it
```

- Config adds tables and raises levels. It never audits less than the code says: an `@Audited`
  table stays audited, at least at its level, and `all` leaves out `@NotAudited` records.
- The choice is made at startup. A reload that changes `marlin.audit` waits for a restart, so
  whether a write was audited never depends on when it ran.
- Every startup logs what's audited and why:

```text
Audited tables: payments (advanced, @Audited), orders (basic,
  marlin.audit.tables), refunds (advanced, marlin.audit.levels).
```

`marlin.audit.enabled: false` turns everything off, `@Audited` tables too, for a test or dev run
that wants speed. The prod profile refuses to start with it, since evidence would stop being
recorded without anything failing.

In an app with `marlin add audit`, the build writes each repository at every level: without
entries, with basic entries and with advanced ones. At startup `Audits` builds the one the
settings choose, so a write runs the same SQL it would with `@Audited` at that level.

## Secrets stay secret

`@Encrypt` and `@NotAudited` columns are recorded as `"changed"`, never with their values:

```json
{"status": {"before": "open", "after": "paid"}, "card": "changed"}
```

An `@Encrypt` column is encrypted afresh on every write, so the database can't tell whether its
value changed. It's listed as `"changed"` whenever an update writes it. A searchable one,
`@Encrypt(searchable = true)`, is compared through its blind index, so it's listed only when
its value changed.

## Reading the history

Inject `AuditLog` to read a row's history, a caller's changes or a time range, newest first:

```java
@Controller("/payments")
@Roles("auditor")
public class PaymentHistoryController {

    private final AuditLog auditLog;

    public PaymentHistoryController(AuditLog auditLog) {
        this.auditLog = auditLog;
    }

    @Get("/{id}/history")
    public Page<AuditEntry> history(@Param UUID id, @Query Integer page) {
        int number = page == null ? 0 : page;
        return auditLog.ofRow("payments", id, PageRequest.of(number, 20));
    }
}
```

`byActor(subject, page)` reads what one caller changed, `between(from, to, page)` a time range,
and `ofRequest(requestId)` everything one request changed. Each `AuditEntry` has the columns
above, with `changes` as a map.

With [tenants](entities.md#multi-tenancy), build it with them, so a tenant's requests read
only that tenant's entries. Outside a request, name the tenant with `tenants.runAs`, or use
`tenants.acrossTenants` for a report on every tenant, as for repositories:

```java
@Provides
static AuditLog auditLog(Db db, Tenants tenants) {
    return new AuditLog(db, tenants);
}
```

## What it costs

A write to an audited table inserts one more row, in the same statement. An advanced update also
reads the row it changes, in that statement. The entry's table has indexes on the row, the
caller and the time, for the reads above.

Choosing tables in config costs nothing per write, since the choice is made once at startup. It
makes the app larger: three generated classes per repository instead of one.

## Testing

Entries are written in tests as they are in production, so a test can check them:

```java
@MarlinTest(AppModule.class)
class PaymentsAuditTest {

    @Test
    void anUpdateRecordsWhatChanged(Payments payments, AuditLog auditLog) {
        Payment payment = payments.insert(Payment.of("open", "1250.50"));
        payments.update(payment.withStatus("paid"));

        AuditEntry last = auditLog.ofRow("payments", payment.id(),
            PageRequest.of(0, 1)).items().getFirst();
        assertEquals(Map.of("before", "open", "after", "paid"),
            last.changes().get("status"));
    }
}
```

## Coming from Spring Boot or NestJS

- **Hibernate Envers** keeps a copy of each audited table (`payments_aud`) and a revision table.
  Marlin keeps one table for every audited table, with the changed values as JSON, and records
  the caller and the request from the request itself.
- **Database triggers**, common with NestJS and TypeORM, see only the app's database user.
  Marlin's entries name the signed-in caller, the tenant and the request.
- **TypeORM subscribers** run after the change, in separate statements. Marlin's entry is part of
  the change's own statement.

## When it fails

**An audited table without the log's table**, when `db/schema.json` doesn't have it:

```text
Payment is @Audited, but db/schema.json has no table marlin_audit_log. Run
  `marlin add audit`, which writes its migration, then `marlin db sync`.
```

**`@NotAudited` on a column of a record that is never audited**, because the record is
`@NotAudited` or the app has no `marlin add audit`, does nothing, so the build fails:

```text
Payment.note is @NotAudited, but Payment isn't audited, so it does nothing.
  Put @Audited on Payment, or remove @NotAudited.
```

**Both on one record**:

```text
Payment is both @Audited and @NotAudited. Keep one.
```

`marlin config check` reports these too, without starting the app.

**Config that names a table no record maps** stops the app at startup:

```text
marlin.audit names order, but no @Table record in this app maps a table of
  that name. The tables are orders.
```

**Auditing turned off in prod**:

```text
marlin.audit.enabled is false in the prod profile, which would stop recording
  audit entries without anything failing. Remove it from the prod config; turn
  auditing off only for test or dev runs.
```

**Config that names tables in an app without `marlin add audit`**:

```text
marlin.audit names orders, but no repository in this app can write audit
  entries. Run `marlin add audit`, which adds marlin-audit and the
  marlin_audit_log table, then `marlin db sync`, and build again.
```

## Related pages

- [Entities](entities.md): `@CreatedBy`, `@UpdatedBy` and the other columns Marlin fills
- [Encrypted columns](encrypted-columns.md)
- [A multi-tenant SaaS API](../recipes/multi-tenant-saas-api.md)
- [Schema checks](schema-checks.md)
