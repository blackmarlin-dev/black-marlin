---
title: Repositories
---

# Repositories

`marlin-data` turns a record and an interface into data access. The annotation processor writes
the implementation as plain JDBC when you build, with the SQL in constants at the top of the
generated class. Nothing is discovered at runtime: there are no proxies, no lazy loading and no
session to flush. Postgres only, for now.

`marlin g res orders` writes all of this for you once the app has `marlin add postgres`.

## Entities

An entity is a record with `@Table`. Each component maps to a column in snake_case
(`customerEmail` to `customer_email`); `@Column("name")` overrides it.

```java
@Table("orders")
public record Order(
    @Id UUID id,
    String customerEmail,
    Status status,
    BigDecimal total,
    List<String> tags,          // text[]
    @Json Address shipTo,       // jsonb
    @Version long version,
    @CreatedAt Instant createdAt,
    @UpdatedAt Instant updatedAt) {
}
```

| Annotation | Meaning |
| --- | --- |
| `@Id` | The primary key. A `UUID` id left null gets a UUIDv7 on insert; a null `Long` id is left to the database (identity column). |
| `@Version` | An `int` or `long` the update checks and increments: optimistic locking. |
| `@CreatedAt`, `@UpdatedAt` | `Instant` or `OffsetDateTime`, set from the database clock. |
| `@TenantId` | The row's tenant; see [multi-tenancy](#multi-tenancy). |
| `@Json` | Stored as `jsonb` with the app's Jackson mapper. |

Column types: `String`, `UUID`, numbers and their boxes, `boolean`, `BigDecimal`, `Instant`,
`OffsetDateTime`, `LocalDate`, `LocalDateTime`, `LocalTime`, `byte[]`, enums (stored by name as
text), and `List` of `String`, `UUID`, `Integer` or `Long` (Postgres arrays). Anything else fails
the build and suggests `@Json`.

## Repositories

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
constraint.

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

The name is `find`, `count`, `exists` or `delete`, then optionally `First` or `TopN`, then `By`
and conditions joined by `And` or `Or`, then optionally `OrderBy<Property>Asc|Desc`. A condition
is a property and an operator:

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

For anything else, inject `Db` and write the JDBC yourself; see [JDBC](data-and-security.md#jdbc).

## Multi-tenancy

Mark the tenant column with `@TenantId` and provide `Tenants`, which says where the current tenant
comes from:

```java
@Table("notes")
public record Note(@Id UUID id, @TenantId String tenantId, String title) {
}

@Provides
static Tenants tenants() {
    return Tenants.fromClaim("tenant");   // the signed-in caller's token claim
}
```

Then every generated query of that entity filters by the current tenant, including `findById`,
`update` and `deleteById`, and `insert` fills the tenant in. A row of another tenant behaves as if
it didn't exist. Writing a row whose `tenantId` names another tenant is a 403; a signed-in caller
without the claim gets a 403 too.

- Outside requests, such as jobs, name the tenant: `tenants.runAs("acme", () -> notes.findAll())`.
- To work on every tenant's rows, such as a billing run: `tenants.acrossTenants("monthly billing",
  () -> ...)`. It's recorded as a `tenancy.across-tenants` [audit event](security.md#audit-events).
- Full-SQL `@Query` methods must filter themselves with `tenant_id = :tenant`, or say
  `@Query(value = "...", acrossTenants = true)`, which then only runs inside `acrossTenants`. The
  build fails otherwise. Condition-only `@Query` methods get the filter added.

## Transactions

Repository calls join the current transaction, so a `@Transactional` service method that calls
several repositories commits or rolls back all of them together. See
[transactions](interceptors.md#transactions).

## Coming next

Checking entities and SQL against a schema snapshot at build time (`marlin db sync`), and loading
nested results such as `OrderDetails(Order, Customer, List<OrderItem>)` with one query per level.
The plan is ADR 0014 (`docs/adr/0014-compile-time-data-layer.md` in the repository).
