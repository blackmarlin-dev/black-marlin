---
title: Data and security
---

# Data and security

## JDBC

`marlin add postgres` adds `marlin-data`, the driver and `db.*` keys.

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

## JWT

`marlin add security` adds `marlin-security` and `auth.jwt-secret: ${JWT_SECRET}`.

```java
@Provides
static JwtGuard jwtGuard(Config config) {
    return JwtGuard.builder().secret(config.require("auth.jwt-secret")).issuer("acme").build();
}
```

Use `@UseGuards(JwtGuard.class)`. The guard verifies HS256 tokens, rejects expired ones with 401
and sets `Principal.current(ctx)`. Take the caller as a parameter with `@CurrentUser`:

```java
@Get("/me")
@UseGuards(JwtGuard.class)
public Profile me(@CurrentUser Principal user) {
    return profiles.of(user.subject());
}
```

Without a signed-in caller, `@CurrentUser` answers 401, so the parameter is never `null`. `RoleGuard.anyOf("ADMIN")` checks roles. OIDC is planned.
