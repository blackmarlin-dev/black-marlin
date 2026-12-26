---
title: Raw SQL with Db
sidebar_label: Raw SQL
---

# Raw SQL with Db

`marlin add postgres` adds `marlin-data`, the driver and `db.*` keys. Most data access goes
through generated [repositories](entities.md); `Db` is the raw-SQL layer underneath them, for the
queries they don't cover.

```java
@Module(exports = Db.class)
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }
}
```

Modules that import `DatabaseModule` can inject `Db`:

```java
@Injectable
public class Balances {

    private final Db db;

    public Balances(Db db) {
        this.db = db;
    }

    public List<User> users() {
        return db.query("select id, name from users",
            r -> new User(r.getObject(1, UUID.class), r.getString(2)));
    }

    public void transfer(UUID from, UUID to, BigDecimal amount) {
        db.inTransaction(tx -> {
            tx.update("update accounts set balance = balance - ? where id = ?",
                amount, from);
            tx.update("update accounts set balance = balance + ? where id = ?",
                amount, to);
            return null;
        });
    }
}
```

`Db` sends an enum parameter by its constant's name. For an enum with `@Stored` codes, pass
`OrderStatus_Stored.code(status)` and read with `OrderStatus_Stored.read(row, column)`; see
[enums stored as codes](entities.md#enums-stored-as-codes).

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
[transactions](../overview/interceptors.md#transactions).

Blocking JDBC is fine: requests run on virtual threads. A `Db` is also a health check: see
[health](../fundamentals/health-and-shutdown.md).

## Testing

Ask for `Db` as a test parameter. It points at the test Postgres:

```java
package com.example.shelf.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class DbTest {

    @Test
    void readsWhatItWrote(Db db) {
        UUID id = UUID.randomUUID();
        db.update("insert into customers (id, name, tax_id, tax_id_index)"
            + " values (?, ?, ?, ?)", id, "Grace", new byte[] {1}, new byte[] {2});

        List<String> names = db.query("select name from customers where id = ?",
            row -> row.getString(1), id);

        assertEquals(List.of("Grace"), names);
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Boot | Node | Black Marlin |
| --- | --- | --- |
| `JdbcTemplate` or `JdbcClient` | `pool.query(...)` from `pg`, knex, or Prisma's `$queryRaw` | `db.query(...)` and `db.update(...)` |
| A `RowMapper` | Rows as plain objects | A lambda over the row |
| `TransactionTemplate` | `dataSource.transaction(...)` | `db.inTransaction(tx -> ...)`, or `@Transactional` |
| HikariCP, set up by Spring Boot | A `pg` pool | A small pool of its own; `db.pool-size` sets its size |

## When it fails

**The database can't be reached at startup**:

```text
IllegalStateException: Can't connect to the database at
  jdbc:postgresql://localhost:55999/data1 to run migrations: Connection refused (connect
  failed). Start the database, check db.url, db.user and db.password (DB_URL, DB_USER,
  DB_PASSWORD in .env), or turn migrations off with marlin.flyway.enabled: false.
```

## Related pages

- [Repositories](repositories.md): generated data access, on top of `Db`
- [Queries](queries.md#query): `@Query` for SQL a repository should own
- [Health and shutdown](../fundamentals/health-and-shutdown.md): the database in `/health/ready`
