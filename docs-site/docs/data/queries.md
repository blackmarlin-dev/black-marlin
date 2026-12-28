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
`slice(size, cursor)`, `aggregate(...)`, `delete()` or `hardDelete()`. `delete()` refuses to run
without a `where`.
`orderBy(Sort)` takes property names from a request, such as `?sort=total`, and answers 400 for an
unknown one. Results are always ordered, with the id last, so pages never overlap.

### Joins

Each relation of an entity gets a path in its metamodel: `Book_.author` for the book's author,
`Book_.chapters` for its chapters. Join the path, then use its properties like the entity's
own:

```java
List<Book> adas = books.select()
    .join(Book_.author)
    .where(Book_.author.name.eq("Ada").and(Book_.title.startsWith("E")))
    .orderBy(Book_.author.name.asc(), Book_.title.asc())
    .list();
```

A path's properties belong to the entity the query starts from, so `where` can't be given a
condition on a table the query doesn't reach, and two relations to one table stay apart:
`Book_.author.name` and `Book_.editor.name`.

- `join` leaves out rows without a related row; `leftJoin` keeps them, and the path's
  properties read as null there.
- A to-one path follows a foreign key to the related row's id. Any other path, such as
  `Book_.chapters`, can match many rows for one book, and the query still returns each book
  once. You can't order by such a path.
- The joined table's tenant and soft-delete filters are part of the join, so a join never
  reaches another tenant's rows or deleted ones.
- `count()`, `exists()`, `page()` and `delete()` filter through the joins too.

Paths come from what the build already knows: the relations in the repository's
[result shapes](relations.md), named after their components; the foreign keys in
`db/schema.json`; and, in an app without that file, a component such as `customerId` when the
app has a `Customer` entity.

To load the related rows as well, end with `into` and a result shape of the repository. It runs
the shape's queries, one per relation, as `books.details(rows)` does:

```java
List<BookDetails> details = books.select()
    .join(Book_.author)
    .where(Book_.author.name.eq("Ada"))
    .into(BookDetails.class)
    .list();
```

### Projections and aggregates

To read some columns instead of whole rows, declare a record in the repository and pass it to
`select`. Each component reads the entity's column of the same name and type:

```java
@Repository
public interface Orders extends CrudRepository<Order, UUID> {
    record OrderTotal(UUID id, BigDecimal total) {}
}
```

```java
List<OrderTotal> totals = orders.select(OrderTotal.class)
    .where(Order_.status.eq(Status.PAID))
    .list();
```

The record goes in the repository because the build writes its row mapper there, as it does
for the entity. For totals, give each component's value with `columns(...)`, in order, and
group with `groupBy`:

```java
// in Orders: record CustomerSpend(String customerEmail, long orders,
//                                 BigDecimal spent) {}
List<CustomerSpend> spend = orders.select(CustomerSpend.class)
    .columns(Order_.customerEmail, Order_.id.count(), Order_.total.sum())
    .where(Order_.status.eq(Status.PAID))
    .groupBy(Order_.customerEmail)
    .having(Order_.total.sum().gt(new BigDecimal("100")))
    .orderBy(Order_.total.sum().desc())
    .list();
```

| Aggregate | On | Type |
| --- | --- | --- |
| `count()`, `countDistinct()` | every property | `Long` |
| `min()`, `max()` | every property | the property's type |
| `sum()` | numbers | `Long` for `int` and `short`, `Double` for `double`, `Float` for `float`, otherwise `BigDecimal` |
| `avg()` | numbers | `Double` for `double` and `float`, otherwise `BigDecimal` |

These are the types Postgres returns, and `columns(...)` must give each component its own
type, or the build says which one differs. `where` filters rows before they're grouped, so it
takes no aggregates; `having` filters the groups.

For one value, end a `select()` with `aggregate`. Every aggregate but `count` is empty over no
rows:

```java
Optional<BigDecimal> revenue = orders.select()
    .where(Order_.status.eq(Status.PAID))
    .aggregate(Order_.total.sum());
```

- `distinct()` leaves out repeated rows, as in `orders.select(Buyer.class).distinct()`.
- A projection ends with `list()`, `first()`, `count()` or `page(PageRequest)`. Its `count()`
  counts rows, groups or distinct values. Keyset `slice()` stays on entity selects, since a
  cursor needs each row's id.
- Results are ordered by `orderBy`, then by the id. A grouped select is ordered by its groups
  instead, and a distinct one by its columns.
- Joins work as above. A to-many join whose columns you read gives a row per related row, as
  in SQL, so `Book_.chapters.id.count()` counts each book's chapters. A join used only in
  `where` doesn't repeat rows.

### Subqueries and exists

A subquery is a repository's `select` of one property. `in` takes it when its type matches the
outer property's, so a subquery of `String`s for a `UUID` column doesn't compile:

```java
// chapters is an injected Chapters repository
List<Book> aboutParsing = books.select()
    .where(Book_.id.in(chapters.select(Chapter_.bookId)
        .where(Chapter_.title.contains("Parsing"))))
    .list();
```

A relation's `exists` asks whether a related row meets a condition on the related entity's own
columns, without a join, so it never repeats a row. `notExists` asks the opposite:

```java
List<Book> longBooks = books.select()
    .where(Book_.chapters.exists(Chapter_.number.gt(20)))
    .list();
```

Both filter the other table by the current tenant and leave out its deleted rows, as joins do.
To lock rows or change them by condition, see
[row locks and bulk updates](locks-and-updates.md).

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
GET /books/authors ran 12 SQL statements, over its @QueryBudget(4). This one ran 5 times:
  select id, name from authors where id = any(?) order by id. A query per row is usually a
  loop: load the rows together, with a result shape or `= any(?)`.
```

The budget counts the handler and the route's interceptors, not middleware or guards. To count
queries in a test without a route, use `QueryLog.capture`:

```java
QueryLog log = QueryLog.capture(() -> orders.findDetailsById(id));
assertEquals(3, log.count(), log.statements().toString());
```

`log.repeated()` lists the statements that ran more than once, which is where a query in a
loop shows up.

## Testing

Tests run the queries against Postgres, with the migrations applied. A typed query is tested
the way it's called:

```java
package com.example.shelf.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import com.example.shelf.orders.entity.Customer;
import com.example.shelf.orders.entity.Order;
import com.example.shelf.orders.entity.Order_;
import com.example.shelf.orders.repository.CustomersRepository;
import com.example.shelf.orders.repository.OrdersRepository;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OrdersQueriesTest {

    @Test
    void findsLargePaidOrders(OrdersRepository orders, CustomersRepository customers) {
        Customer ada = customers.insert(new Customer(null, "Ada", "GB-1818"));
        Order large = orders.insert(order(ada, Order.Status.PAID, "250.00"));
        orders.insert(order(ada, Order.Status.PAID, "5.00"));
        orders.insert(order(ada, Order.Status.NEW, "300.00"));

        List<Order> found = orders.select()
            .where(Order_.customerId.eq(ada.id())
                .and(Order_.status.eq(Order.Status.PAID))
                .and(Order_.total.ge(new BigDecimal("100"))))
            .list();

        assertEquals(List.of(large), found);
    }

    private static Order order(Customer customer, Order.Status status, String total) {
        return new Order(null, customer.id(), "ada@example.com", status,
            new BigDecimal(total), 0, null);
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Data | TypeORM or Prisma | Black Marlin |
| --- | --- | --- |
| Derived queries, such as `findByStatus` | `find({ where: { status } })` | The same names, checked when you build |
| `@Query` with JPQL, or `nativeQuery = true` | `query(sql)`, or `$queryRaw` | `@Query` with SQL, checked against Postgres by `marlin db sync` |
| Specifications, the Criteria API or Querydsl | `QueryBuilder`, or Prisma's `where` objects | `select()` with the generated `Order_` properties; or TypeORM's syntax with [`createQueryBuilder`](query-builder.md) |
| `Join` in the Criteria API, or `join` in Querydsl | `leftJoin("order.customer", "customer")`, or Prisma's `include` | `join(Order_.customer)`, then `Order_.customer.name` |
| `in` with a subquery, or `exists`, in the Criteria API or Querydsl | `where(qb => ...)` with a subquery, or Prisma's `some` | `Book_.id.in(chapters.select(Chapter_.bookId))`, `Book_.chapters.exists(...)` |
| Projections, `groupBy` and `having` in the Criteria API or Querydsl | `select`, `addSelect`, `groupBy` and `getRawMany()`, or Prisma's `groupBy` | `select(Record.class)` with `columns(...)`, `groupBy` and `having` |
| `Pageable` and `Page` | `skip` and `take` | `PageRequest` and `Page`; `slice()` for keyset pages |
| Hibernate statistics, or a library that counts queries | Logging every query | `@QueryBudget` and `QueryLog` |

## When it fails

**A method name with a property the entity doesn't have**:

```text
BookmarksRepository.java:22: error: findByTitel refers to 'titel', which isn't a component
  of Bookmark (did you mean title?). Components: id, ownerId, url, title, note, version,
  createdAt, updatedAt.
```

**A parameter of the wrong type**:

```text
BookmarksRepository.java:22: error: findByCreatedAtAfter compares createdAt (Instant) with
  parameter after (String). Give the parameter the component's type.
```

**Too few parameters**:

```text
BookmarksRepository.java:22: error: findByTitleAndNote needs a parameter for note but has
  only 1. Add it, in the order the name uses them.
```

**A `@Query` parameter the SQL doesn't use**:

```text
BookmarksRepository.java:23: error: Parameter title of mine isn't used in its @Query. Add
  :title to the SQL, or remove the parameter.
```

**A new `@Query` in an app with [`db/schema.json`](schema-checks.md)**, until the sync has
checked it:

```text
BookmarksRepository.java:23: error: The @Query on BookmarksRepository.search isn't in
  db/schema.json yet, so its SQL hasn't been checked. Run `marlin db sync`, then commit
  db/schema.json.
```

**A path without its join** fails the build, when the chain is written in one expression:

```text
BookSearch.java:10: error: Book_.author.name needs .join(Book_.author) or
  .leftJoin(Book_.author) on this select.
```

A chain that starts from a variable is checked when the query runs, with the same message.
The build check is a javac plugin in marlin-processor, which `marlin new` turns on with
`-Xplugin:Marlin` in `compileJava`; an app made before it can add the same lines.

**A record component that isn't a column of the entity**, in a select without `columns(...)`:

```text
OrderReport.java:9: error: StatusCount.orders isn't a component of Order.
  Rename it after one of Order's components, or give each component's value
  with columns(...).
```

**A value of another type than its component**:

```text
OrderReport.java:10: error: Summary.total is BigDecimal, but columns(...)
  gives it Order_.id.count(), which is Long. Make the component Long.
```

**A column that's neither grouped nor aggregated**, which Postgres would refuse:

```text
OrderReport.java:12: error: Summary.id isn't grouped or aggregated. Add its
  column to groupBy(...), or aggregate it, such as with max().
```

**An aggregate in `where`**:

```text
OrderReport.java:13: error: where(...) can't compare total.sum(): where
  filters rows before they're grouped. Compare it in having(...), on a
  select(Record.class) with groupBy(...).
```

**A relation's column in `exists`**, which takes the related table's own columns:

```text
OrderJobs.java:15: error: Book_.chapters.exists(...) takes a condition on the
  related table's own columns, not Chapter_.book.title. Write that query with
  @Query.
```

Like a missing join, each is checked when the query runs if the chain starts from a variable.

**A condition on an entity the query doesn't start from** doesn't compile, since `where`
takes conditions on the root: `orders.select().where(Customer_.country.eq("NG"))` is an
`incompatible types` error. Join the relation and write `Order_.customer.country`.

## Related pages

- [Repositories](repositories.md): the methods every repository has
- [Row locks and bulk updates](locks-and-updates.md): `forUpdate()`, `update().set(...)`
- [Query builder (TypeORM syntax)](query-builder.md): `createQueryBuilder("order")`
- [Relations](relations.md): a query that also loads related rows
- [Schema checks](schema-checks.md#query-sql): `@Query` SQL checked against Postgres
- [Raw SQL with Db](sql.md): queries a repository can't express
