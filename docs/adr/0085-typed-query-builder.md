# 0085. The typed query builder: joins, projections, aggregates, locks, updates and subqueries

**Status:** Proposed, before launch · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0048](0048-one-database-of-each-kind.md)

## Context
`select()` (ADR 0014, A2) builds a query on one entity from the generated `Order_` properties,
so a misspelt column or a wrong value type is a compile error:

```java
orders.select()
    .where(Order_.status.eq(Status.PAID).and(Order_.total.ge(min)))
    .orderBy(Order_.createdAt.desc())
    .limit(20)
    .list();
```

It ends with `list`, `first`, `count`, `exists`, `page`, `slice` and `delete`, adds the tenant and
soft-delete filters itself, and always orders by the id last. Teams coming from TypeORM's
`SelectQueryBuilder`, Querydsl, jOOQ or the Criteria API look for more, and today fall back to
`@Query` SQL or `Db` for each of these:

| They write | Today |
| --- | --- |
| A join that filters on the related table (`orders where customer.country = 'NG'`) | `@Query` |
| A join that loads the related rows | A result shape, loaded by a second call: `orders.details(rows)` |
| Some columns, into a smaller record | `@Query` |
| `count`, `sum`, `avg`, `min`, `max` with `group by` and `having` | `@Query` |
| `select ... for update` (`skip locked`, `nowait`) | `Db` with SQL |
| `update orders set status = ... where ...` | `Db` with SQL, or load and save each row |
| `where customer_id in (select ...)`, `exists (...)` | `@Query` |
| `distinct` | `@Query` |

`@Query` is checked against Postgres by `marlin db sync`, so none of this is unsafe. But a search
screen that adds a join only when a filter is set can't be one `@Query`, and the moment a query
leaves `select()` it loses the typed properties.

## Decision
`select()` grows to cover the table above, keeping its rules: every column is a generated
property, every value is a bound parameter, the tenant and soft-delete filters are added, and a
query that compiles names only columns that exist.

### 1. Joins through the generated relations
The processor already knows each foreign key a result shape uses (ADR 0014, C1). It now writes a
property for each relation into the metamodel: `Order_.customer` (to one), `Customer_.orders`
(to many).

```java
List<Order> nigerian = orders.select()
    .join(Order_.customer)
    .where(Customer_.country.eq("NG").and(Order_.status.eq(Status.PAID)))
    .list();
```

- `join` is an inner join, `leftJoin` a left join. A condition on a joined table's property
  needs that join, or it fails the build: "Customer_.country needs .join(Order_.customer) or
  .leftJoin(...) on this select."
- Joining a to-many relation can repeat the root row; `list()` returns each root row once.
- Loading the related rows uses the result shapes that exist (ADR 0014):
  `orders.select().where(...).into(OrderDetails.class).list()` runs the same queries as
  `orders.details(rows)`: one per relation, never one per row.

### 2. Projections into records
```java
public record OrderTotal(UUID id, BigDecimal total) {}

List<OrderTotal> totals = orders.select(OrderTotal.class)
    .where(Order_.status.eq(Status.PAID))
    .list();
```
The record's components are matched to the entity's by name and type at build time. A component
the entity doesn't have fails with the closest name; `@Column("...")` on the component maps
another name. The processor writes the projection's row mapper, as it does for entities.

### 3. Aggregates, `group by` and `having`
```java
public record CustomerSpend(UUID customerId, long orders, BigDecimal spent) {}

List<CustomerSpend> spend = orders.select(CustomerSpend.class)
    .columns(Order_.customerId, Order_.id.count(), Order_.total.sum())
    .where(Order_.status.eq(Status.PAID))
    .groupBy(Order_.customerId)
    .having(Order_.total.sum().gt(new BigDecimal("100000")))
    .orderBy(Order_.total.sum().desc())
    .list();
```
- `count()`, `countDistinct()`, `sum()`, `avg()`, `min()`, `max()` on properties; `sum` and `avg`
  only on numbers. Each has the Java type Postgres returns (`count` is `long`, `sum` of an
  `int` is `long`, `avg` is `BigDecimal`), and `columns(...)` must match the record's components
  in order and type, or the build says which one differs.
- A column in `columns` that's neither grouped nor aggregated fails the build, as Postgres would
  fail the query.
- `orders.select().aggregate(Order_.total.sum())` returns one value, for a total without a record.

### 4. Row locks
```java
Optional<Account> account = accounts.select()
    .where(Account_.id.eq(id))
    .forUpdate()
    .first();
```
`forUpdate()`, `forNoKeyUpdate()`, `forShare()`, with `.skipLocked()` or `.noWait()`. A locking
select outside a transaction throws, naming `@Transactional` or `db.transaction(...)`, since the
lock would end with the statement. The ledger (ADR 0084) and job queues use it.

### 5. Updates and deletes by condition
```java
long shipped = orders.update()
    .set(Order_.status, Status.SHIPPED)
    .set(Order_.shippedAt, Instant.now())
    .where(Order_.status.eq(Status.PAID).and(Order_.createdAt.lt(cutoff)))
    .execute();
```
- `set` takes a property and a value of its type; `setNull` needs a nullable column. `@Version`
  is incremented and `@UpdatedAt` and `@UpdatedBy` are set, as `update(entity)` does.
- Like `delete()`, `update()` refuses to run without a `where`; `.all()` says you mean every row.
- On a soft-delete entity, `delete()` sets `deleted_at` as it does today; `hardDelete()` removes.

### 6. Subqueries and `exists`
```java
orders.select()
    .where(Order_.customerId.in(customers.select(Customer_.id)
        .where(Customer_.country.eq("NG"))))
    .list();

customers.select()
    .where(Customer_.orders.exists(Order_.status.eq(Status.PAID)))
    .list();
```
A subquery is a `select` of one property, so `in` checks its type against the outer property's.
`exists` and `notExists` take a to-many relation and a condition on it.

### 7. `distinct`, and what stays the same
`distinct()` on any select. Paging (`page`, `slice`), `orderBy(Sort)` from a request, query
budgets (ADR 0014, E1) and the Dev UI's query timeline work on every new form.

### 8. SQL dialects
Rendering goes through one internal query model, so MySQL and Oracle (ADR 0048) render the same
query in their own SQL when they arrive. Postgres is first. ADR 0086's builder renders through the
same model.

### 9. Tests
Every form runs on Postgres in `tests/data`, including the tenant and soft-delete filters on joined
tables and the generated SQL in a snapshot. Each new build check gets a failing-build test in
`marlin-processor`.

## Plan
Before launch, in three phases with their own commits:
1. **The query model and joins:** the internal model that `select()` renders through, relation
   properties in the metamodel, `join`, `leftJoin`, `into(Shape.class)`, `distinct`.
2. **Projections and aggregates:** `select(Record.class)`, `columns`, aggregates, `groupBy`,
   `having`, `aggregate(...)`, with their build checks.
3. **Locks, updates and subqueries:** `forUpdate` and the rest, `update().set()`, `in(select)`,
   `exists`.

`marlin-metadata.json` doesn't change: the builder is a Java API, not routes or config.

## Not doing
- An ORM's lazy loading or dirty checking (ADR 0014): a query runs when it ends with `list()` or
  another terminal method, and returns plain records.
- Window functions, `with` (CTEs), `union` and recursive queries in the builder: they stay in
  `@Query`, checked by `marlin db sync`.
- Joins with conditions other than the foreign key (`join ... on a.x = b.y and ...`): `@Query`.

## Consequences
- Most dynamic queries no longer need SQL, and keep compile-time checks when they grow a join, a
  projection or a total.
- The metamodel grows by one property per relation, and the processor by checks for projections
  and aggregates.
- One query model now renders all of marlin-data's builders, so a second dialect is one renderer.
