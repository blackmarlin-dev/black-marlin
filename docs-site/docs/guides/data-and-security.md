---
title: Data and security
---

# Data and security

## JDBC

`marlin add postgres` adds `marlin-data`, the driver and `db.*` keys. Most data access goes
through generated [repositories](data.md); `Db` is the raw-SQL layer underneath them, for the
queries they don't cover.

```java
@Module(exports = Db.class)
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }
}

List<User> users = db.query("select id, name from users", r -> new User(r.getObject(1, UUID.class), r.getString(2)));

db.inTransaction(tx -> {
    tx.update("update accounts set balance = balance - ? where id = ?", amount, from);
    tx.update("update accounts set balance = balance + ? where id = ?", amount, to);
    return null;
});
```

`Db` sends an enum parameter by its constant's name. For an enum with `@Stored` codes, pass
`OrderStatus_Stored.code(status)` and read with `OrderStatus_Stored.read(row, column)`; see
[enums stored as codes](data.md#enums-stored-as-codes).

**Nulls on hot paths.** A Java `null` reaches Postgres without a type, and Postgres' driver then
asks the server to describe the statement. From then on, every run of that statement on the
connection costs an extra round trip to the database, even with values. Generated repositories
send each null with its column's type. In your own SQL, wrap a value that can be null with
`Sql.typed`, naming its Postgres type:

```java
db.update("update orders set note = ?, shipped_at = ? where id = ?",
    Sql.typed(note, "text"), Sql.typed(shippedAt, "timestamptz"), id);
```

`Sql.json(value)` and `Sql.array(type, values)` already carry their types.

Inside a transaction, every call on the `Db` joins it. Usually you'll mark a service method
`@Transactional` rather than call `inTransaction` yourself; see
[transactions](interceptors.md#transactions).

Blocking JDBC is fine: requests run on virtual threads. A `Db` is also a health check: see
[health](health-and-shutdown.md).

## Migrations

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
Postgres in Docker and the migrations run on it: see [testing](testing.md#a-database-in-tests).

## Security

Routes are denied by default. `@Public`, `@Authenticated`, `@Roles` and `@Permission` say who may
call each one, and `marlin add security` adds JWT sign-in. See [security and access](security.md).
