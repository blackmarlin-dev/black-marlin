---
title: Entities
---

# Entities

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
| `@DeletedAt` | Soft delete; see [soft delete](#soft-delete). |
| `@CreatedBy`, `@UpdatedBy` | Who added and last changed the row; see [who changed a row](#who-changed-a-row). |
| `@Json` | Stored as `jsonb` with the app's Jackson mapper. |

Column types: `String`, `UUID`, numbers and their boxes, `boolean`, `BigDecimal`, `Instant`,
`OffsetDateTime`, `LocalDate`, `LocalDateTime`, `LocalTime`, `byte[]`, enums (stored by name as
text, or [as codes](#enums-stored-as-codes)), and `List` of `String`, `UUID`, `Integer` or `Long`
(Postgres arrays). Anything else fails the build and suggests `@Json`.

### Enums stored as codes

An enum is stored by its constant's name unless its constants carry `@Stored`. Then every table,
query and migration stores the value you give instead:

```java
public enum OrderStatus {
    @Stored("P") PENDING("Waiting for payment"),
    @Stored("S") SHIPPED("In transit"),
    @Stored("D") DELIVERED("Completed");

    private final String description;

    OrderStatus(String description) {
        this.description = description;
    }
}

@Table("orders")
public record Order(@Id UUID id, OrderStatus status, String customerEmail) {
}
```

The entity doesn't change: the mapping belongs to the enum, so every column of that type stores
`P`, `S` and `D`. Values that are all whole numbers (`@Stored("1")`, `@Stored("2")`) are stored as
numbers in an integer column (`smallint` in a draft); anything else is text. There's no
position-based storage, so adding a constant never changes what existing rows mean, and renaming
one never means rewriting rows.

The build writes `OrderStatus_Stored` next to the enum (`Order_Status_Stored` for an enum nested in
`Order`), and the generated repository uses it everywhere it reads or sends the column:

```java
// orders is an injected Orders repository (see Repositories)
orders.insert(new Order(null, OrderStatus.PENDING, "ada@example.com"));   // status = 'P'
orders.findByStatus(OrderStatus.SHIPPED);                                 // where status = 'S'
orders.findByStatusIn(List.of(OrderStatus.PENDING, OrderStatus.SHIPPED)); // status = any(?), sent as {P,S}
orders.select().where(Order_.status.eq(OrderStatus.DELIVERED)).list();   // where status = 'D'

@Query("status = :status and customer_email = :email")
List<Order> mine(OrderStatus status, String email);                       // :status is sent as 'P'
```

Keyset cursors carry the code too, and a sort on the column orders by the stored value (`D`, `P`,
`S`), not by the constants' order.

The build fails, naming the fix, when only some constants have `@Stored`, when two share a value,
or when a value is blank. A row holding a value the enum doesn't have fails the read with the
column and the value: `Column status holds X, which no OrderStatus constant is stored as.`

`@Stored` doesn't change JSON: responses still show `PENDING`. Use Jackson's `@JsonValue` if the
API should show the code as well.

**Hand-written SQL.** `Db` sends an enum parameter by its name, because it can't find the mapping
without reflection. Pass the code and read the column through the generated class:

```java
// db is the injected Db (see Raw SQL with Db)
List<OrderStatus> statuses = db.query(
    "select status from orders where customer_email = ? and status <> ?",
    row -> OrderStatus_Stored.read(row, 1),
    email, OrderStatus_Stored.code(OrderStatus.DELIVERED));
```

`OrderStatus_Stored` also has `of(code)`, `codes(collection)` for an `any(?)` array, and `CODES`.

**Moving a column from names to codes.** `marlin g migration` drafts the column and its check for
new tables and columns. It can't convert a column that already holds names, because the schema
snapshot doesn't record check constraints. Write that migration yourself; adapt the constraint name
to yours (`\d orders` in `psql` shows it):

```sql
alter table orders drop constraint orders_status_check;
update orders set status = case status
    when 'PENDING' then 'P'
    when 'SHIPPED' then 'S'
    when 'DELIVERED' then 'D'
end;
alter table orders add constraint orders_status_check check (status in ('P', 'S', 'D'));
```

For numbers, convert the type in the same statement:
`alter table orders alter column priority type smallint using case priority when 'LOW' then 1 ... end;`.

## Indexes and unique values

Declare the indexes a table needs on its record, next to the queries that rely on them:

```java
@Table("users")
@Index({"tenantId", "createdAt desc"})                  // several columns, with order
@Index(value = "tags", using = Index.Using.GIN)         // arrays and jsonb
@Unique({"tenantId", "handle"})                         // unique together
public record User(@Id UUID id, @Unique String email, @Index UUID teamId, UUID tenantId, String handle,
                   List<String> tags, Instant createdAt) {
}
```

- On a component, `@Index` and `@Unique` cover that column. On the record, they name components,
  each with `asc` or `desc` if the order matters, and repeat for several indexes.
- `using` takes `BTREE` (the default), `HASH`, `GIN`, `GIST` and `BRIN`. `where` makes a partial
  index, in SQL: `@Unique(where = "deleted_at is null")`.
- The name defaults to Postgres's pattern, `users_team_id_idx` and `users_email_key`; `name`
  sets another.
- The build rejects what Postgres would: an unknown component (with the closest name), `HASH`
  over several columns, a unique index that isn't `BTREE`, `desc` on an index that keeps no
  order, a name longer than 63 characters, and an index on an `@Encrypt` column.

With [`db/schema.json`](schema-checks.md), the build checks each
declaration against the table, and [`marlin g migration`](schema-checks.md#drafting-migrations) drafts the
missing ones:

```text
User.java:9: error: users needs the index (tenant_id, created_at desc) for @Index on User. Run
`marlin g migration` to draft it, or remove the @Index.
```

An index with the same columns, order, method and predicate counts under any name. The table can
hold more indexes than the records declare; `marlin g migration --list-undeclared` lists them.

A duplicate in a declared unique index answers 409 naming the field, in the same `errors` list
as a validation failure, so a sign-up form can show it next to the input:

```json
{ "status": 409, "detail": "A User with this email already exists.",
  "errors": [{ "field": "email", "message": "is already taken" }] }
```

The [TypeScript client](../apis/typescript-client.md) reads it as `error.fields.email`. Over gRPC it's
`ALREADY_EXISTS`, with the field in its details.

## Who changed a row

`@CreatedBy` and `@UpdatedBy` hold the subject of the signed-in caller who added and last changed
the row:

```java
@Table("memos")
public record Memo(@Id UUID id, String body, @CreatedBy String createdBy, @UpdatedBy String updatedBy) {
}
```

`insert` sets both, `update` and `upsert` set `@UpdatedBy`, and `update` never changes
`@CreatedBy`. During a request the principal always wins, so a request body can't claim someone
else wrote the row. Outside a request (a job or an import), on a public route, the record's own
value is written. Use `String`, or `UUID` or `Long` when your subjects are those. A subject that
doesn't fit the type fails the write and says so. Deleting doesn't change `@UpdatedBy`.

## Soft delete

Soft delete is switched on by the entity, not the repository. Give the entity a nullable
`@DeletedAt` column, and the same `CrudRepository` marks rows instead of removing them:

```java
@Table("memos")
public record Memo(@Id UUID id, String body, @DeletedAt Instant deletedAt) {
}

@Repository
public interface Memos extends CrudRepository<Memo, UUID> {
}
```

Extend `SoftDeleteRepository<Memo, UUID>` instead only when you also want `restoreById` and
`purgeById` (below). It's a separate interface so that calling them on a table without
`@DeletedAt` is a compile error: the build fails when its entity has no `@DeletedAt`.

- `deleteById`, `deleteBy...` methods and `select().where(...).delete()` set `deleted_at` to the
  database's `now()`. Each marks only live rows, so deleting twice returns `false` (or 0) the
  second time.
- Every generated read skips deleted rows: `findById`, `findAll`, `count`, `existsById`, methods
  by name, condition-only `@Query`, `select()`, and related rows in
  [result shapes](relations.md). `update` of a deleted row is a 404.
- `SoftDeleteRepository` adds `restoreById(id)`, which makes the row live again, and
  `purgeById(id)`, which removes it from the table.
- `upsert` with a deleted row's id makes it live again with the new values.
- For a trash view, `select().withDeleted()` includes deleted rows; add
  `where(Memo_.deletedAt.isNotNull())` for only those.
- A full-SQL `@Query` that selects from the table must mention `deleted_at` itself, with
  `deleted_at is null` or `deleted_at is not null`, or the build fails and says so.

Unique constraints still see deleted rows. If a value must be reusable after a delete, make the
index partial: `@Unique(where = "deleted_at is null")`. A `@Unique` on a soft-delete record
without `where` warns at build time.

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
  () -> ...)`. It's recorded as a `tenancy.across-tenants` [audit event](../security/audit-events.md).
- Full-SQL `@Query` methods must filter themselves with `tenant_id = :tenant`, or say
  `@Query(value = "...", acrossTenants = true)`, which then only runs inside `acrossTenants`. The
  build fails otherwise. Condition-only `@Query` methods get the filter added.
