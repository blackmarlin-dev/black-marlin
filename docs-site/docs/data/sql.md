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
