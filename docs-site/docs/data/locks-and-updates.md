---
title: Row locks and bulk updates
sidebar_label: Locks and bulk updates
---

# Row locks and bulk updates

A typed [`select()`](queries.md#typed-queries) can lock the rows it returns, as
`select ... for update` does, and a repository's `update()` changes the rows a condition picks in
one statement. Together they're a job queue: each worker claims rows no other worker holds.

```java
@Injectable
public class Picking {

    private final Orders orders;

    public Picking(Orders orders) {
        this.orders = orders;
    }

    /** Ships up to ten paid orders, skipping those another worker holds. */
    @Transactional
    public List<Order> shipNext() {
        List<Order> batch = orders.select()
            .where(Order_.status.eq(Status.PAID))
            .orderBy(Order_.createdAt.asc())
            .limit(10)
            .forUpdate()
            .skipLocked()
            .list();
        orders.update()
            .set(Order_.status, Status.SHIPPED)
            .where(Order_.id.in(batch.stream().map(Order::id).toList()))
            .execute();
        return batch;
    }
}
```

## Row locks

| Method | SQL | Others meanwhile |
| --- | --- | --- |
| `forUpdate()` | `for update` | can't change, delete or lock the rows |
| `forNoKeyUpdate()` | `for no key update` | as above, but can insert rows that reference them |
| `forShare()` | `for share` | can read and share-lock the rows, but not change them |

After the lock, `skipLocked()` leaves out rows another transaction holds, and `noWait()` fails
at once instead of waiting for them.

- A lock lasts until the transaction ends, so a locking select runs in a `@Transactional` method
  or in `db.inTransaction(...)`. Outside one it throws, since the lock would end with the
  statement.
- `list()`, `first()`, `page()`, `slice()` and `into(...)` lock the rows they return. `count()`,
  `exists()`, `delete()` and `aggregate(...)` return no rows to lock, so they refuse a lock.
- With joins, only the entity's own rows are locked (`for update of orders`), and a left join's
  missing rows don't get in the way.

## Updates by condition

```java
long shipped = orders.update()
    .set(Order_.status, Status.SHIPPED)
    .set(Order_.customerEmail, "returns@example.com")
    .where(Order_.status.eq(Status.PAID).and(Order_.createdAt.lt(cutoff)))
    .execute();
```

`execute()` returns how many rows changed. As `update(entity)` does, it adds one to the
`@Version`, sets `@UpdatedAt`, and sets `@UpdatedBy` to the signed-in principal (kept as it was
when no one is signed in). It changes only the current tenant's rows, and only live ones on an
entity with `@DeletedAt`.

- `set` takes a property and a value of its type; `setNull` clears a column.
- The id, the `@TenantId` and the columns `update()` keeps current can't be set.
- A condition can use a relation's columns after `join(...)`, as a select does.
- Without a `where`, `execute()` refuses to run; `all()` says you mean every row.

On an entity with `@DeletedAt`, `select().where(...).delete()` marks rows deleted, and
`hardDelete()` removes them. With `withDeleted()` it removes rows already marked too, such as to
empty the trash:

```java
long purged = memos.select()
    .withDeleted()
    .where(Memo_.deletedAt.lt(Instant.now().minus(Duration.ofDays(30))))
    .hardDelete();
```

## Coming from Spring Boot or NestJS

| Spring Data | TypeORM | Black Marlin |
| --- | --- | --- |
| `@Lock(PESSIMISTIC_WRITE)` and a `SKIP_LOCKED` hint | `setLock("pessimistic_write")` and `setOnLocked("skip_locked")` | `forUpdate().skipLocked()` |
| `@Modifying @Query("update ...")` | `createQueryBuilder().update().set({...}).where(...)` | `update().set(...).where(...).execute()` |
| `deleteAllInBatch` past a soft delete | `delete()` past `softDelete()` | `hardDelete()` |

## When it fails

**A lock on a statement that returns no rows** fails the build, when the chain is written in
one expression:

```text
OrderJobs.java:12: error: count() can't lock rows: Postgres locks the rows a
  select returns. Remove forUpdate(), or lock the rows with list() first.
```

**A locking select outside a transaction** fails when it runs:

```text
IllegalStateException: forUpdate() locks rows until the transaction ends, but
  this select runs outside one, so the lock would end with the statement. Run
  it in a @Transactional method or in db.inTransaction(...).
```

**An update without a condition**:

```text
OrderJobs.java:13: error: update() without where(...) would change every
  Order. Add a condition, or call all() to change every row.
```

**A column `update()` keeps current**:

```text
OrderJobs.java:14: error: version is the @Version of Order, which update()
  doesn't set. Leave it out: update() keeps it current.
```

A chain held in a variable gets the same messages when it runs. `setNull` on a primitive
component, such as a `long`, fails the build too, since the column can't be null.

## Related pages

- [Queries](queries.md): the typed `select()` these build on
- [Transactions](../overview/interceptors.md#transactions): `@Transactional`
- [Raw SQL with Db](sql.md): statements a repository can't express
