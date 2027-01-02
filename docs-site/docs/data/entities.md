---
title: Entities
---

# Entities

`marlin-data` turns a record and an interface into data access. The annotation processor writes
the implementation as plain JDBC when you build, with the SQL in constants at the top of the
generated class. Nothing is discovered at runtime: there are no proxies, no lazy loading and no
session to flush. Postgres only, for now.

## Quick start

With Postgres added, `marlin g en` writes an entity and `marlin g repo` its repository, here in
a module of their own:

```bash
marlin g mo orders
marlin g en order -p orders
marlin g repo orders -p orders
```

```text
Created src/main/java/com/example/shelf/orders/OrdersModule.java
Registered OrdersModule in src/main/java/com/example/shelf/AppModule.java (imports)
Created src/main/java/com/example/shelf/orders/entity/Order.java
Created src/main/java/com/example/shelf/orders/repository/OrdersRepository.java
Registered OrdersRepository in src/main/java/com/example/shelf/orders/OrdersModule.java
  (providers)
Registered DatabaseModule in src/main/java/com/example/shelf/orders/OrdersModule.java
  (imports)
```

```java
package com.example.shelf.orders.entity;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/**
 * A row of orders. Components map to snake_case columns (customerEmail to customer_email), and
 * an id left null gets a UUIDv7. Add the components you need, then run `marlin g migration`: with
 * db/schema.json in the project, it drafts the table from this record.
 */
@Table("orders")
public record Order(@Id UUID id) {
}
```

Add the components you need, then let `marlin g migration` draft the table from the record (see
[drafting migrations](schema-checks.md#drafting-migrations)). `marlin g res orders` writes the
entity and the repository together with a service, a controller and a test.

When you know the columns already, list them, and one command writes the record with its
components, the `create table` migration and the repository
([generating records from fields](../cli/records-from-fields.md)):

```bash
marlin g en order 'customerEmail:string(120)' total:decimal -p orders \
  --migration --repo
```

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
| `@Json` | Stored as `jsonb` with the app's Jackson mapper: a record or class, or a list or map of them, such as `Map<String, Object>` for free-form JSON. |

Column types: `String`, `UUID`, numbers and their boxes, `boolean`, `BigDecimal`, `Instant`,
`OffsetDateTime`, `LocalDate`, `LocalDateTime`, `LocalTime`, `byte[]`, enums (stored by name as
text, or [as codes](#enums-stored-as-codes)), and `List` of `String`, `UUID`, `Integer` or `Long`
(Postgres arrays). With [marlin-money](../techniques/money.md#storing-money), an
`@InCurrency("NGN") Money` is a `numeric` column and a `Currency` its code. Anything else fails
the build and suggests `@Json`.

### Column sizes and rules

`@Column` also says what the column is like: how long a `String` can be, the digits a
`BigDecimal` holds, whether it allows null, and whether inserts and updates write it.

```java
@Table("accounts")
public record Account(
    @Id UUID id,
    @Column(length = 80, unique = true, comment = "Where statements go")
    String email,
    @Column(nullable = true) String nickname,
    @Column(precision = 12, scale = 2) BigDecimal accountBalance,
    @Column(insertable = false, updatable = false) Instant openedAt,
    @Column(insertable = false, updatable = false) String emailDomain) {
}
```

| Attribute | Meaning |
| --- | --- |
| `name`, or `value` | The column, when it isn't the component's name in snake_case. |
| `nullable` | The column allows null. Without it, a draft writes `not null`. |
| `unique` | A unique index on the column, like `@Unique`. |
| `length` | The most characters a `String` holds: `character varying(80)`. |
| `precision`, `scale` | A `BigDecimal`'s digits in all, and after the point: `numeric(12,2)`. |
| `columnDefinition` | The column in SQL, such as `"numeric(19,4) default 0"`. The build compares its type. |
| `insertable`, `updatable` | `false` leaves the column out of inserts or updates. The row read back has what Postgres set. |
| `comment` | The column's comment in the database. |

Migrations still make the table: `@Column` runs no SQL. With
[`db/schema.json`](schema-checks.md), the build compares each attribute with the column, and
[`marlin g migration`](schema-checks.md#drafting-migrations) drafts the change:

```text
Account.java:15: error: accounts.account_balance is numeric(12,2), but
  Account.accountBalance has @Column(precision = 19, scale = 4). Change the
  column in a new migration (`marlin g migration` drafts it), or change the
  attribute.
```

- A column at least as big passes: `character varying(120)` or `text` for `length = 80`, and
  `numeric(14,2)` or plain `numeric` for `precision = 12, scale = 2`. A different scale fails.
- `insertable = false` needs a default, an identity or a trigger on a `NOT NULL` column, or
  every insert fails. With both `false`, a component can read a generated column
  (`generated always as (...) stored`).
- A different `comment` is a warning, and the draft writes `comment on column`.
- The build rejects what can't fit the component: `length` on anything but a `String`,
  `precision` on anything but a `BigDecimal`, a `scale` without a `precision`, and
  `nullable = true` on a primitive.
- A MongoDB document names its fields with `@Field`; `@Column` there fails the build.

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
orders.insert(new Order(null, OrderStatus.PENDING, "ada@example.com"));  // status = 'P'
orders.findByStatus(OrderStatus.SHIPPED);                                // status = 'S'
// status = any(?), sent as {P,S}
orders.findByStatusIn(List.of(OrderStatus.PENDING, OrderStatus.SHIPPED));
orders.select().where(Order_.status.eq(OrderStatus.DELIVERED)).list();  // status = 'D'

@Query("status = :status and customer_email = :email")
List<Order> mine(OrderStatus status, String email);                      // :status as 'P'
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

**Enums you can't annotate.** An enum from a library, or from a domain module kept free of
frameworks, can't carry `@Stored`. Name it in `@StoredLowercase` on any class of the app, and each
constant is stored as its name in lowercase: `WAITING_HUMAN` as `waiting_human`.

```java
@StoredLowercase(ExecutionState.class)
@Table("stage_executions")
public record StageExecution(@Id UUID id, ExecutionState state) {
}
```

The build writes `ExecutionState_Stored` and runs the same checks. An enum keeps one stored form,
so one named there can't also have `@Stored` constants.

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
public record User(@Id UUID id, @Unique String email, @Index UUID teamId, UUID tenantId,
                   String handle, List<String> tags, Instant createdAt) {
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
User.java:9: error: users needs the index (tenant_id, created_at desc) for @Index on User.
  Run `marlin g migration` to draft it, or remove the @Index.
```

An index with the same columns, order, method and predicate counts under any name. The table can
hold more indexes than the records declare; `marlin g migration --list-undeclared` lists them.

A duplicate in a declared unique index answers 409 naming the field, in the same `errors` list
as a validation failure, so a sign-up form can show it next to the input:

```json
{ "status": 409, "detail": "Another user already has this email.",
  "errors": [{ "field": "email", "message": "is already taken" }] }
```

The detail names the entity and fields in words: `@Unique({"ownerId", "url"})` on `Bookmark`
answers "Another bookmark already has this owner ID and URL." When users read it, write your
own with `message`; the `errors` list still names each field:

```java
@Table("bookmarks")
@Unique(value = {"ownerId", "url"}, message = "You've already saved this link.")
public record Bookmark(@Id UUID id, UUID ownerId, String url, String title) {
}
```

MongoDB's `@Unique` takes the same `message`.

The [TypeScript client](../apis/typescript-client.md) reads it as `error.fields.email`. Over gRPC it's
`ALREADY_EXISTS`, with the field in its details.

## Who changed a row

`@CreatedBy` and `@UpdatedBy` hold the subject of the signed-in caller who added and last changed
the row:

```java
@Table("memos")
public record Memo(@Id UUID id, String body, @CreatedBy String createdBy,
                   @UpdatedBy String updatedBy) {
}
```

`insert` sets both, `update` and `upsert` set `@UpdatedBy`, and `update` never changes
`@CreatedBy`. During a request the principal always wins, so a request body can't claim someone
else wrote the row. Outside a request (a job or an import), on a public route, the record's own
value is written. Use `String`, or `UUID` or `Long` when your subjects are those. A subject that
doesn't fit the type fails the write and says so. Deleting doesn't change `@UpdatedBy`.

These keep only the latest change. For every change, with the values before and after, see
[Audit logs](audit-logs.md).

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
- For a tenant per host, such as `acme.shelf.app`, use `Tenants.fromSubdomain("shelf.app")`:
  see [Tenants from subdomains](tenants-from-subdomains.md).

## Testing

Tests get their own Postgres with the migrations applied, so a repository is tested against the
real table. Ask for it as a test parameter. Here `Order` has a customer, an email, a status, a
total, a version and a creation time:

```java
package com.example.shelf.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.example.shelf.AppModule;
import com.example.shelf.orders.entity.Customer;
import com.example.shelf.orders.entity.Order;
import com.example.shelf.orders.repository.CustomersRepository;
import com.example.shelf.orders.repository.OrdersRepository;
import dev.blackmarlin.testing.MarlinTest;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OrdersRepositoryTest {

    @Test
    void insertReturnsTheRow(OrdersRepository orders, CustomersRepository customers) {
        Customer ada = customers.insert(new Customer(null, "Ada", "GB-1815"));
        Order order = orders.insert(new Order(null, ada.id(), "ada@example.com",
            Order.Status.NEW, new BigDecimal("12.50"), 0, null));

        assertNotNull(order.id());
        assertEquals(0, order.version());
        assertNotNull(order.createdAt());
        assertEquals(order, orders.getById(order.id()));
    }
}
```

`insert` returns the row as the database stored it, so the id, the version and the timestamps
are there to check.

## Coming from Spring Boot or NestJS

| Spring Boot (JPA, Hibernate) | NestJS (TypeORM, Prisma) | Black Marlin |
| --- | --- | --- |
| An `@Entity` class | An `@Entity()` class, or a Prisma `model` | A `@Table("orders")` record |
| `@Id @GeneratedValue` | `@PrimaryGeneratedColumn('uuid')` | `@Id UUID id`, a UUIDv7 when null |
| `@Version` | `@VersionColumn()` | `@Version` |
| `@CreationTimestamp`, `@UpdateTimestamp` | `@CreateDateColumn()`, `@UpdateDateColumn()` | `@CreatedAt`, `@UpdatedAt`, from the database clock |
| `@CreatedBy` with an `AuditorAware` bean | A subscriber that sets the column | `@CreatedBy`, `@UpdatedBy`, from the signed-in caller |
| `@Enumerated(STRING)` or an `AttributeConverter` | An `enum` column | Enums by name, or codes with `@Stored` |
| `@SoftDelete` or `@SQLDelete` (Hibernate) | `@DeleteDateColumn()` | `@DeletedAt` |
| `@JdbcTypeCode(SqlTypes.JSON)` | A `jsonb` column | `@Json` |
| `@Table(indexes = ...)` | `@Index()` | `@Index` and `@Unique`, checked against the table |
| `@Column(length = 80, precision = 19, scale = 4)` | `@Column({ length: 80, nullable: true })` | `@Column(length = 80)`, checked against the table |

What's different:

- **A record doesn't change.** There's no dirty checking and nothing to flush: to change a row,
  make a new record and call `update`. Builders and withers help with wide records: see
  [builders and withers](../fundamentals/builders-and-withers.md).
- **No relations on the entity.** An entity holds its foreign key as a value, such as
  `UUID customerId`; [result shapes](relations.md) load related rows when a query asks for them.
- **No schema from code.** The table comes from a migration you commit. `marlin g migration`
  drafts it from the record.
- **Not null unless it says so.** JPA's `@Column` assumes a column allows null. Here a component
  is `NOT NULL` unless it has `@Column(nullable = true)` or a `@Nullable`, as in TypeORM.

## When it fails

**A type with no column type**:

```text
Bookmark.java:24: error: Bookmark.link is a java.net.URI, which marlin-data can't map to a
  column. Use a String, UUID, number, boolean, BigDecimal, java.time type, byte[], enum,
  or a List of String, UUID, Integer or Long; or mark it @Json to store it as jsonb.
```

**A component the table doesn't have**, once the app has [`db/schema.json`](schema-checks.md):

```text
Bookmark.java:23: error: Bookmark.notes maps to column notes, which bookmarks doesn't
  have. Did you mean note? Name the column with @Column("..."), or add it in a new
  migration and run `marlin db sync`.
```

**A generated column without `@Column(insertable = false, updatable = false)`**:

```text
Account.java:17: error: accounts.email_domain is a generated column, so
  inserts and updates can't write it, and Account.emailDomain would write it.
  Remove emailDomain from Account, or mark it @Column(insertable = false,
  updatable = false) to read it.
```

**`@Column(unique = true)` without the index**:

```text
Account.java:13: error: accounts needs the unique index (email) for
  @Column(unique = true) on Account.email. Run `marlin g migration` to draft
  it, or remove unique = true.
```

**`@Stored` on only some constants**:

```text
Visibility.java:5: error: Visibility.SHARED has no @Stored value, but the other constants
  do. Add @Stored("...") to it: every constant needs its own stored value.
```

**An index on a component that doesn't exist**:

```text
Bookmark.java:19: error: @Index on Bookmark names titel, which Bookmark has no component
  for (did you mean title?). Use the record's component names: id, ownerId, url, title,
  note, version, createdAt, updatedAt.
```

## Related pages

- [Repositories](repositories.md): reading and writing the rows
- [Relations](relations.md): loading related rows with an entity
- [Schema checks](schema-checks.md): the record checked against the table, and drafted migrations
- [Encrypted columns](encrypted-columns.md): `@Encrypt` on a component
- [Generating records from fields](../cli/records-from-fields.md): an entity, its migration and
  its repository from a field list
