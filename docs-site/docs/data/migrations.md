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
