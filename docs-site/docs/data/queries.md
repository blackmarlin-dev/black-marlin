---
title: Queries
---

# Queries

A repository reads rows four ways: methods whose names say the query, `@Query` methods with
your SQL, typed `select()` queries built from the generated properties, and keyset pages. A
query budget caps how many statements a route may run.

## Queries by method name

```java
List<Order> findByStatus(Status status);
Optional<Order> findFirstByCustomerEmailIgnoreCaseOrderByCreatedAtDesc(String email);
List<Order> findTop10ByStatusInAndTotalGreaterThan(List<Status> statuses, BigDecimal min);
Page<Order> findByStatus(Status status, PageRequest page);
List<Order> findByCustomerEmailContaining(String part, Sort sort);
long countByStatus(Status status);
boolean existsByCustomerEmail(String email);
long deleteByStatusAndCreatedAtBefore(Status status, Instant before);
```

The name is `find`, `count`, `exists` or `delete`, then optionally `First` or `TopN`, then an
optional word that only names what's loaded (`findDetailsById`), then `By` and conditions joined
by `And` or `Or`, then optionally `OrderBy<Property>Asc|Desc`. A condition is a property and an
operator:

| Operator | SQL |
| --- | --- |
| (none), `Is`, `Equals` | `= ?` |
| `Not` | `<> ?` |
| `In`, `NotIn` | `= any(?)`, with a `List` parameter |
| `LessThan`, `LessThanEqual`, `GreaterThan`, `GreaterThanEqual`, `Before`, `After` | `<`, `<=`, `>`, `>=` |
| `Between` | `between ? and ?` |
| `Like`, `NotLike` | your pattern as given |
| `StartingWith`, `EndingWith`, `Containing` | `like`, with `%` and `_` in the value matched literally |
| `IsNull`, `IsNotNull`, `True`, `False` | no parameter |
| `...IgnoreCase` | `lower(column) = lower(?)` |

A trailing `Sort` or `PageRequest` parameter sorts or pages the result. Methods can return the
entity, or a record of some of its components (`List<Summary>`), and only those columns are read.

The build checks every name: an unknown property suggests the closest one
(`findByStatuss refers to 'statuss' ... (did you mean status?)`), and parameter types and counts
must match.

## `@Query`

Import `dev.blackmarlin.data.Query`. It shares its name with the HTTP `@Query` for query-string
parameters, which repositories don't use.

A condition on the entity's table, with optional `order by`:

```java
@Query("status = :status and total >= :min order by created_at desc")
List<Order> large(Status status, BigDecimal min);

@Query("customer_email = :email")
Page<Order> ofCustomer(String email, PageRequest page);
```

Or a full statement, mapped to a record by column label, to a single value, or a row count:

```java
@Query("select status, count(*) as orders from orders group by status order by status")
List<StatusCount> countsByStatus();      // record StatusCount(Status status, long orders)

@Query("select sum(total) from orders where status = :status")
Optional<BigDecimal> totalFor(Status status);

@Query("update orders set status = 'SHIPPED' where id = any(:ids) and status = 'PAID'")
int ship(List<UUID> ids);
```

`:name` binds the method parameter with that name; every parameter must be used. `::type` casts
and text in quotes are left alone. A `List` parameter is sent as a Postgres array.

## Typed queries

For queries whose shape depends on the request, such as search endpoints with optional
filters, use `select()`. The build writes `Order_` next to `Order`, with one typed property per
column, so a misspelt column or a wrong value type is a compile error:

```java
// orders is an injected Orders repository (see Repositories)
List<Order> paid = orders.select()
    .where(Order_.status.eq(Status.PAID).and(Order_.total.ge(min)))
    .orderBy(Order_.createdAt.desc())
    .limit(20)
    .list();
```

Build conditions step by step from `Condition.always()`, which matches every row:

```java
Condition<Order> where = Condition.always();
if (status != null) {
    where = where.and(Order_.status.eq(status));
}
if (email != null) {
    where = where.and(Order_.customerEmail.contains(email));
}
return orders.select().where(where).orderBy(sort).page(page);
```

| On every property | On text properties |
| --- | --- |
| `eq`, `ne`, `gt`, `ge`, `lt`, `le`, `between` | `like` (your pattern) |
| `in(list)`, `notIn(list)` | `startsWith`, `endsWith`, `contains` (value taken literally) |
| `isNull()`, `isNotNull()` | `eqIgnoreCase` |
| `asc()`, `desc()` for `orderBy` | |

Conditions combine with `and`, `or` and `not()`. Comparing with `null` throws: write
`isNull()`. Lists, `@Json` and `byte[]` components have no property, because they can't be
compared in SQL.

A `Select` ends with `list()`, `first()`, `count()`, `exists()`, `page(PageRequest)`,
`slice(size, cursor)`, or `delete()`. `delete()` refuses to run without a `where`.
`orderBy(Sort)` takes property names from a request, such as `?sort=total`, and answers 400 for an
unknown one. Results are always ordered, with the id last, so pages never overlap.

## Keyset pagination

`page()` uses `OFFSET`, so Postgres reads and throws away every earlier row: page 1000 is slow,
and a row inserted meanwhile shifts every later page by one. `slice()` continues after the last
row it returned instead:

```java
@Get
public Slice<OrderView> list(@Query String cursor) {
    return orders.select()
        .where(Order_.status.eq(Status.PAID))
        .orderBy(Order_.createdAt.desc())
        .slice(50, cursor)              // null for the first page
        .map(OrderView::of);
}
```

```json
{ "items": [ ... ], "next": "MmE0ZjE..." }
```

The client sends `next` back to get the following page; it's `null` on the last one. The query
is `where (created_at, id) < (?, ?) order by created_at desc, id desc limit 51`, which an index on
`(created_at, id)` answers directly. Mixed directions, such as `status.asc(), total.desc()`, work
too, with a longer `or` condition. Order by columns that are never null.

A cursor from another query or order, or one that was edited, is answered with 400.

For anything else, inject `Db` and write the JDBC yourself; see [JDBC](sql.md).

## Query budgets

`@QueryBudget(n)` on a route, or on a controller for each of its routes, is the most SQL
statements the route may run:

```java
@Get("/{id}")
@QueryBudget(4)
public OrderDetails findOne(@Param UUID id) {
    return orders.findDetailsById(id).orElseThrow();
}
```

Every statement `Db` sends is counted for the request it belongs to, including work handed to
`async(...)`. Going over the budget depends on `marlin.query-budget.on-exceeded`:

| Value | Default in | What happens |
| --- | --- | --- |
| `fail` | the `test` profile | the request answers 500 with the reason, so the test that made it fails |
| `warn` | the `dev` profile | a warning in the log for every request over the budget |
| `log` | everywhere else | a warning at most once a minute per route |

```text
GET /books/authors ran 12 SQL statements, over its @QueryBudget(4). This one ran 5 times: select
id, name from authors where id = any(?) order by id. A query per row is usually a loop: load the
rows together, with a result shape or `= any(?)`.
```

The budget counts the handler and the route's interceptors, not middleware or guards. To count
queries in a test without a route, use `QueryLog.capture`:

```java
QueryLog log = QueryLog.capture(() -> orders.findDetailsById(id));
assertEquals(3, log.count(), log.statements().toString());
```

`log.repeated()` lists the statements that ran more than once, which is where a query in a
loop shows up.
