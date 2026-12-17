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

Blocking JDBC is fine: requests run on virtual threads. Migrations live in
`src/main/resources/db/migration`; the Flyway integration is planned.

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
