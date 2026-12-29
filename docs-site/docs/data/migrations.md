---
title: Migrations
---

# Migrations

`marlin add postgres` also adds `marlin-flyway`. When the app starts, before it accepts requests,
Flyway applies the SQL files in `src/main/resources/db/migration` that haven't run yet, in version
order, and records each in the `flyway_schema_history` table:

```text
src/main/resources/db/migration/
  V1__create_payments.sql      # marlin g res payments writes one
  V2__add_payment_status.sql   # marlin g migration add-payment-status
```

```text
11:07:00.512  INFO    marlin.migrations         Applied 1 migration in 41 ms (V2 add payment status); the database is at version 2
```

Never edit a migration that has run anywhere: Flyway checks every applied file's checksum and
refuses to start if one changed. Add a new migration instead.

A failure stops the app from starting, with a message that says what to do: start the database
or check `DB_URL`, or fix the SQL in the named file. Settings, all optional:

```yaml
marlin:
  flyway:
    enabled: true                       # false skips migrations
    datasource: db                      # reads db.url, db.user, db.password
    locations: classpath:db/migration   # comma-separated
    schemas: public                     # the first holds the history table
    baseline-on-migrate: false          # true to adopt a database that already has tables
```

Flyway's `clean` (drop everything) is always disabled. In tests, `marlin-testcontainers` starts
Postgres in Docker and the migrations run on it: see [testing](../overview/testing.md#a-database-in-tests).

## Writing one

`marlin g migration` writes the next file. With [`db/schema.json`](schema-checks.md) in the
project, it drafts the SQL from what the records need; `--empty` writes an empty one for SQL of
your own. After adding `int priority` to `Order`:

```bash
marlin g migration add-order-priority
```

```text
Created src/main/resources/db/migration/V7__add_order_priority.sql
Note: Drafted from the difference between the @Table records and db/schema.json. Review
  it, then run `marlin db sync` and build.
```

```sql
-- add_order_priority
-- Drafted by `marlin g migration` from the difference between the @Table records and db/schema.json.
-- Review every statement: Flyway applies it once each, at startup, and nothing here is undone.
-- It drafts the foreign keys result shapes follow and the indexes @Index and @Unique declare, but
-- no other keys, indexes or constraints, and it never drops a column or a table: add what you need.
-- Order.priority: rows that already exist get 0.
alter table orders add column priority integer not null default 0;
```

Read the draft, then run `marlin db sync` so the build checks the records against the new
schema.

`marlin g field Order priority:int` does both steps: it adds the component to the record and
drafts the `alter table` migration, and lists the code that creates an `Order` and now needs the
value ([changing a record](../cli/records-from-fields.md#changing-a-record)).

## Testing

Every test run applies the migrations to an empty Postgres, so a migration that fails breaks
the tests before it reaches a shared database. Tests that need rows insert their own, through a
repository or `Db`.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Flyway or Liquibase, run at startup | TypeORM migrations, or `prisma migrate deploy` | Flyway, run at startup before the port opens |
| `spring.flyway.*` | `migrationsRun: true` | `marlin.flyway.*` |
| `ddl-auto: update` | `synchronize: true` | No schema changes from code: `marlin g migration` drafts SQL you read and commit |

## When it fails

**SQL Postgres rejects.** With `db/schema.json`, `marlin db sync` finds it first, on a throwaway
database:

```text
error: V8__add_order_note.sql failed on a fresh database:
psql:/migrations/V8__add_order_note.sql:1: ERROR:  type "txet" does not exist
LINE 1: alter table orders add column note txet;
                                           ^
Fix the SQL in src/main/resources/db/migration/V8__add_order_note.sql, then run marlin db
  sync again.
```

Without it, the app stops at startup, before it opens its port:

```text
ERROR   command.DbMigrate         Migration of schema "public" to version "8 - add order
  note" failed! Changes successfully rolled back.
IllegalStateException: Database migration failed: Failed to execute script
  V8__add_order_note.sql
-----------------------------------------------
SQL State  : 42704
Message    : ERROR: type "txet" does not exist
Location   : db/migration/V8__add_order_note.sql
Line       : 1
Fix the migration in src/main/resources/db/migration. If it already ran somewhere, don't
  edit it: add a new migration that makes the change.
```

**A migration edited after it ran**:

```text
IllegalStateException: Database migration failed: Validate failed: Migrations have failed
  validation
Migration checksum mismatch for migration version 7
-> Applied to database : 367980035
-> Resolved locally    : 689460685
Either revert the changes to the migration, or run repair to update the schema history.
Fix the migration in src/main/resources/db/migration. If it already ran somewhere, don't
  edit it: add a new migration that makes the change.
```

## Related pages

- [Schema checks](schema-checks.md): `marlin db sync`, and drafting migrations from records
- [Generating records from fields](../cli/records-from-fields.md): `marlin g entity` and
  `marlin g field` write the record and its migration together
- [Seeding the dev database](seeding.md): rows to develop with
- [Testing](../overview/testing.md#a-database-in-tests): Postgres in Docker for tests
