# 0085. The typed query builder: joins, projections, aggregates, locks, updates and subqueries

**Status:** Built · **Date:** 2026-12-27 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0048](0048-one-database-of-each-kind.md)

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
The metamodel gets a path for each relation of the entity: `Order_.customer` (to one),
`Customer_.orders` (to many). A path holds the related table's properties, typed to the query's
root, so a condition on a joined table is a condition on the root like any other:

```java
List<Order> nigerian = orders.select()
    .join(Order_.customer)
    .where(Order_.customer.country.eq("NG").and(Order_.status.eq(Status.PAID)))
    .list();
```

- `where` takes only conditions on the root, so a table the query doesn't start from can't be
  named by mistake, and two relations to the same table are two paths:
  `Order_.billingAddress.city` and `Order_.shippingAddress.city`.
- `join` is an inner join, `leftJoin` a left join. A path used without its join fails when the
  query runs, naming the join to add: "Order_.customer.country needs .join(Order_.customer) or
  .leftJoin(Order_.customer) on this select." Written in one chain, it fails the build with the
  same message, through ADR 0086's javac plugin.
- A relation's path is found where the processor already looks: the entity's result shapes in
  its own repository (`@Via`, named by the component, so `Book_.author` and `Book_.editor`), the
  foreign keys in `db/schema.json` (named by the column without `_id`, and by the other table for
  the reverse), and without a snapshot a component such as `customerId` when the app has a
  `Customer` entity. Two
  candidates for one name, or a name a component already has, give no path; the shape or
  `@Query` still works.
- A to-one join follows a foreign key to the related row's id, and never repeats a root row. Any
  other join can, so `list()` filters through it with `id in (select ...)` and returns each root
  row once; ordering by such a path is refused, since one root row has many values.
- The joined table's tenant and soft-delete filters go into the join's `on`, so a left join keeps
  the root rows and never shows another tenant's or a deleted row.
- `count`, `exists`, `page` and `delete` filter through the joins the same way.
- Loading the related rows uses the result shapes that exist (ADR 0014):
  `orders.select().where(...).into(OrderDetails.class).list()` runs the same queries as
  `orders.details(rows)`: one per relation, never one per row.

### 2. Projections into records
```java
@Repository
public interface Orders extends CrudRepository<Order, UUID> {
    record OrderTotal(UUID id, BigDecimal total) {}
}

List<OrderTotal> totals = orders.select(OrderTotal.class)
    .where(Order_.status.eq(Status.PAID))
    .list();
```
The record is declared in the entity's repository, as result shapes are: marlin-data reads rows
without reflection, so the processor writes the record's row mapper, and it only sees the
records it's given. The components are matched to the entity's by name and type at build time,
and one the entity doesn't have fails with the closest name. A record with other names gives
each component its value with `columns(...)` (section 3).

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
- `having` compares aggregates; `where` filters rows before they're grouped and refuses them.
- `orders.select().aggregate(Order_.total.sum())` returns one value, for a total without a record.

### 4. Row locks
```java
Optional<Account> account = accounts.select()
    .where(Account_.id.eq(id))
    .forUpdate()
    .first();
```
`forUpdate()`, `forNoKeyUpdate()`, `forShare()`, with `.skipLocked()` or `.noWait()`. A locking
select outside a transaction throws, naming `@Transactional` or `db.inTransaction(...)`, since
the lock would end with the statement. `count()`, `exists()`, `delete()` and `aggregate(...)`
return no rows to lock and refuse one; with joins, only the root's rows are locked
(`for update of orders`). The ledger (ADR 0084) and job queues use it.

### 5. Updates and deletes by condition
```java
long shipped = orders.update()
    .set(Order_.status, Status.SHIPPED)
    .set(Order_.shippedAt, Instant.now())
    .where(Order_.status.eq(Status.PAID).and(Order_.createdAt.lt(cutoff)))
    .execute();
```
- `set` takes a property and a value of its type; `setNull` refuses a primitive component, at
  build time. `@Version` is incremented and `@UpdatedAt` and `@UpdatedBy` are set, as
  `update(entity)` does; with no one signed in, `@UpdatedBy` keeps its value. Those columns, the
  id and the `@TenantId` can't be set, and neither can a relation's.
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
A subquery is a repository's `select` of one property, so `in` checks its type against the outer
property's. `exists` and `notExists` take a relation and a condition on the related entity's own
columns; both filter the related table by tenant and soft delete, as joins do.

### 7. `distinct`, and what stays the same
`distinct()` on a projection (section 2): an entity's rows are unique by their id, and a join
already returns each root row once. `page`, `orderBy(Sort)` from a request, query budgets
(ADR 0014, E1) and the Dev UI's query timeline work on every new form. `slice` stays on entity
selects and orders by the root's own columns, since its cursor needs the row's id.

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
   paths in the metamodel, `join`, `leftJoin`, `into(Shape.class)`.
2. **Projections and aggregates:** `select(Record.class)`, `columns`, aggregates, `groupBy`,
   `having`, `aggregate(...)`, `distinct`, with their build checks.
3. **Locks, updates and subqueries:** `forUpdate` and the rest, `update().set()`, `in(select)`,
   `exists`.

`marlin-metadata.json` doesn't change: the builder is a Java API, not routes or config.

## Not doing
- Paths more than one relation deep (`Order_.customer.address.city`) and paths through a join
  table: they stay result shapes or `@Query`.
- An ORM's lazy loading or dirty checking (ADR 0014): a query runs when it ends with `list()` or
  another terminal method, and returns plain records.
- Window functions, `with` (CTEs), `union` and recursive queries in the builder: they stay in
  `@Query`, checked by `marlin db sync`.
- Joins with conditions other than the foreign key (`join ... on a.x = b.y and ...`): `@Query`.

## Consequences
- Most dynamic queries no longer need SQL, and keep compile-time checks when they grow a join, a
  projection or a total.
- The metamodel grows by one path per relation, and the processor by checks for projections
  and aggregates.
- One query model now renders all of marlin-data's builders, so a second dialect is one renderer.

## Phase 3 as built (2026-12-28)
- Conditions keep their values in order with their SQL, so an `exists` adds the related table's
  tenant parameter where it stands; `Condition.sql()` and `params()` refuse a condition with a
  subquery, whose SQL depends on the query that runs it.
- `select(Property)` is a default method of `CrudRepository`, returning a `Subquery`; `update()`
  is generated, with the columns it keeps current. An `exists` inside `exists`, or a relation's
  column in one, is refused with `@Query` as the fix.
- `hardDelete()` removes rows of a soft-delete entity, and with `withDeleted()` rows already
  marked; `delete()` keeps marking them.
- Build checks: a lock on a statement without rows, a second lock or a wait without one; an
  update that sets nothing, has no `where` or `all()`, sets a column twice, a relation's column
  or one it keeps current, or clears a primitive; a relation's column in `exists`; and a
  subquery's paths without their joins, checked as a chain of its own.

## Phase 2 as built (2026-12-28)
- Projection records are the records declared in the repository that aren't result shapes; the
  processor writes a row mapper for each, and `select(Record.class)` refuses any other with the
  fix. Without `columns(...)` a record needs every component to be the entity's by name and
  type; `@Column` on a component isn't a way to map another name, `columns(...)` is.
- Properties, aggregates and orderings share one `Expression` type. Number columns are
  `NumberProperty<E, T, S, A>`, typed with what `sum` and `avg` return, and every generated
  property carries a reader, so `aggregate(Order_.createdAt.max())` reads an `Instant`.
- A to-many join whose columns a projection reads is joined straight, a row per related row, so
  totals over it work; one only filtered by keeps going through `id in (...)`. Reading one
  to-many relation while joining another is refused, since every total would count rows twice.
- Ordering is total: after `orderBy`, a grouped select orders by its groups, a distinct one by
  its columns, and any other by the id.
- The build checks (ADR 0086's plugin): the record is the repository's and isn't a result
  shape; its components without `columns(...)`; the count and types of `columns(...)`; ungrouped
  columns; aggregates in `where`, and in an entity select's `orderBy`. The same checks run when
  the query does, for chains held in variables; types in `columns(...)` are only checked at
  build time, since the JDBC reads convert.

## Phase 1 as built (2026-12-28)
- Conditions keep their columns as references until a `Select` renders them, so a query with
  joins qualifies every column and one without them writes the same SQL as before.
- Paths, `join`, `leftJoin` and `into(Shape.class)` as in section 1, with the syntax changed from
  the first draft (`Customer_.country`) to paths (`Order_.customer.country`): the first draft
  didn't type-check, since conditions on two entities are two types, and couldn't tell two joins
  to one table apart.
- `distinct` moved to phase 2, with projections.
- `tests/data` runs every form on Postgres, with the SQL of a to-one and a to-many join checked
  as text; `RelationPathsTest` checks where paths come from and that a condition on another
  entity doesn't compile.

