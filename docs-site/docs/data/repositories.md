---
title: Repositories
---

# Repositories

A repository is an interface. The build writes its implementation, with plain JDBC and the SQL in
constants you can read.

```java
@Repository
public interface Orders extends CrudRepository<Order, UUID> {
}
```

List it in a module's providers, and import the module that provides `Db`:

```java
@Module(imports = DatabaseModule.class, providers = {OrdersService.class, Orders.class})
public final class OrdersModule {
}
```

`CrudRepository` gives you:

| Method | Does |
| --- | --- |
| `findById(id)`, `getById(id)` | `Optional`, or a 404 naming the entity and id. |
| `findAllById(ids)`, `findAll()`, `findAll(Sort)`, `findAll(PageRequest)` | Lists, sorted by property name, or a `Page` with the total. |
| `count()`, `existsById(id)` | |
| `insert(row)`, `insertAll(rows)` | Returns the stored row (with id, timestamps, version). `insertAll` sends multi-row inserts, as many rows per statement as Postgres's parameter limit allows. |
| `update(row)` | Writes every column but the id, tenant and creation time. A stale `@Version` is a 409; a missing row is a 404. |
| `upsert(row)` | Insert, or update when the id exists. |
| `deleteById(id)` | `true` when a row was deleted. |

Writes are explicit: there's no `save` that guesses between insert and update, and nothing
cascades to other tables. A unique, foreign-key or check violation becomes a 409 naming the
constraint. A duplicate in a unique index the record [declares](entities.md#indexes-and-unique-values) names
the field instead.

To see each repository method's SQL without opening the generated class, use the Dev UI's
[Data section](../fundamentals/dev-mode.md#entities-and-repositories).

## Transactions

Repository calls join the current transaction, so a `@Transactional` service method that calls
several repositories commits or rolls back all of them together. See
[transactions](../overview/interceptors.md#transactions).

## Coming next

MySQL behind the same API, as ADR 0014 (`docs/adr/0014-compile-time-data-layer.md` in the
repository) plans, and `@Cached` reads backed by Redis (ADR 0016). After that, in this order
(ADR 0041): aggregates, conditions on related rows and Postgres operators in `select()`;
pgvector; PostGIS points; typed calls to stored procedures; and composite primary keys. Until
then, a `@Query` does each of these, checked against Postgres at build time.
