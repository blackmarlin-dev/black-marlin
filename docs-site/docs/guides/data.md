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
constraint. A duplicate in a unique index the record [declares](#indexes-and-unique-values) names
the field instead.

To see each repository method's SQL without opening the generated class, use the Dev UI's
[Data section](dev-mode.md#entities-and-repositories).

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

With [`db/schema.json`](#checking-entities-and-sql-against-the-schema), the build checks each
declaration against the table, and [`marlin g migration`](#drafting-migrations) drafts the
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

The [TypeScript client](frontend-client.md) reads it as `error.fields.email`. Over gRPC it's
`ALREADY_EXISTS`, with the field in its details.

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

## Related rows

To load an order with its customer and items, declare the result as a record that starts with
the entity, followed by what's related to it:

```java
public record OrderDetails(Order order, Customer customer, List<OrderItem> items) {
}

@Repository
public interface Orders extends CrudRepository<Order, UUID> {

    Optional<OrderDetails> findDetailsById(UUID id);

    Page<OrderDetails> findDetailsByStatus(Status status, PageRequest page);

    List<OrderDetails> details(List<Order> orders);   // for rows from select()
}
```

After the entity, each component is one of these:

| Component | What it holds |
| --- | --- |
| `Customer customer` | one related row, or `null` when the key is null |
| `List<OrderItem> items` | the related rows, ordered by id; empty when there are none |
| `CustomerCard customer` or `List<ItemLine> items` | a record built the same way around the related entity, for another level |

The orders are read first, then each component with one query, however many orders came back:
`select ... from order_items where order_id = any(?)`. `OrderDetails` above always takes three
queries (four as a `Page`, which also counts), for one order or a thousand. Nothing is loaded later or on access. Every related row is
a `@Table` record, and a tenant-scoped one keeps its tenant filter.

The build finds how tables relate from the foreign keys in `db/schema.json` (see below). For a
single row, the key can be on the entity (`orders.customer_id` references `customers.id`) or on
the related table, as long as that column is unique (`invoices.order_id` with a unique index).
For a `List`, the key is on the related table. The entity holding the key needs a component for
it, such as `UUID customerId`, and both keys need the same type.

When two foreign keys link the same tables, or the build has no `db/schema.json`, name the column
with `@Via`:

```java
public record BookDetails(Book book, @Via("author_id") Author author, @Via("editor_id") Author editor) {
}
```

```text
error: BookDetails.author could follow books.author_id or books.editor_id. Say which with
@Via("author_id").
```

Without a snapshot, the build can't tell whether a key on the related table is unique, so a
single-row component checks it when loading. Two rows with the same key fail with a message
naming the column. A `@Unique` on that component of the related record settles it at build time.

### Many-to-many

When a join table holds only the two keys, name it with `@Via(table = ...)`; there's no entity for
it:

```java
public record OrderView(Order order, @Via(table = "order_tags") List<Tag> tags) {
}
```

The build finds the join table's foreign keys to `orders` and `tags` in `db/schema.json`. Without
a snapshot, or when a table links to itself, name the columns:
`@Via(table = "order_tags", from = "order_id", to = "tag_id")`. It's one query for the component,
however many orders: the tags joined to `order_tags` where `order_id = any(?)`, the only join
there is. It reads only: add and remove links with an entity for the join table, or a `@Query`.

A full-SQL `@Query` can return a shape too, when it selects the entity's columns:
`@Query("select * from orders where ...") List<OrderDetails> late()`. A method that takes the
entity, or a list of it, and returns the shape loads it for rows you already have, such as from
`select()` or a keyset `slice`.

There are no joins, so each row comes back once and a query's cost doesn't multiply with the
number of related rows. A record that holds itself, such as `CategoryTree(Category category,
List<CategoryTree> children)`, doesn't build, because it would load without end. Give each level
its own record instead. To read counts or sums, use a `@Query`.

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
  [result shapes](#related-rows). `update` of a deleted row is a 404.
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

## Encrypted columns

`@Encrypt` keeps a column's values encrypted in the database, so a stolen login, a copied table
or a backup shows only ciphertext. The app encrypts before writing and decrypts while reading:

```java
@Table("customers")
public record Customer(@Id UUID id, String name,
                       @Encrypt(searchable = true) String taxId,
                       @Encrypt byte[] scan,
                       @Encrypt @Json BankDetails bank) {
}
```

- `String`, `byte[]` and `@Json` components can be encrypted. The column is `bytea`, which the
  [schema check](#checking-entities-and-sql-against-the-schema) expects and `marlin g migration`
  drafts.
- Values are AES-256-GCM, bound to their table and column: a value copied into another column
  doesn't decrypt, and a changed byte fails the read and names the column.
- `@Id`, `@Version`, timestamps, `@TenantId`, `@CreatedBy`/`@UpdatedBy` and `@DeletedAt` can't
  be encrypted.

### Keys

Keys come from config, so they can live in a [secret store or encrypted secrets](configuration.md#secrets):

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile prod
marlin secrets set marlin.encryption.index-key --generate --profile prod   # for searchable columns
```

`--generate` writes 32 random bytes in base64 without showing them. Each key has an id (`k1`
here), which is stored with every value, so old values still decrypt after a new key is added.
With more than one key, `marlin.encryption.primary` names the one new values use. The test
profile makes random keys when none are set; other profiles without keys fail at startup, naming
the command above.
The same keys encrypt values outside columns through [`Encryptor`](security.md#hashing-and-encrypting).
`marlin.data.encryption`, the settings' earlier name, still works; `marlin doctor` suggests
renaming it.

### Searching

Encrypted values can't be compared, sorted or matched by prefix: the build rejects
`findByTaxIdStartingWith` or `OrderByTaxId`, and `Customer_.taxId` offers only `isNull`,
`isNotNull` and `eq`. `eq` and `findByTaxId(String)` need `@Encrypt(searchable = true)`, which
adds a `bytea` column, `tax_id_index` by default (`@Encrypt(index = "...")` names another),
holding an HMAC-SHA256 of the value under `index-key`. The index shows which rows share a value,
so add it only for columns you look up.

### Rotating keys

1. Add the new key next to the old one and make it primary:
   `marlin.encryption.keys.k2` and `marlin.encryption.primary: k2`. With a
   [secret store](configuration.md#secret-stores) polling, the running app picks it up without a
   restart; it checks the new keys first and keeps the old ones if they don't work.
2. Move old values to the new key, from a job or a one-off command:
   `Encryption.reencrypt(db, Customer_.ENCRYPTED)`. It works in batches by id and returns how many
   values it rewrote; run it until it returns 0.
3. Remove `k1`. A value still under a removed key fails to read and says which key to add back.

A new `index-key` needs `Encryption.reindex(db, Customer_.ENCRYPTED)`; searches miss rows until it
finishes.

### Encrypting an existing column

Add the `bytea` column next to the plain one, encrypt the existing rows, then drop the plain
column in a later migration:

```java
Encryption.encryptExisting(db, Customer_.ENCRYPTED, "tax_id_plain", "tax_id");
```

It encrypts rows whose encrypted column is still null, and fills the blind index too.

## Checking entities and SQL against the schema

`marlin db sync` applies your migrations to a throwaway Postgres in Docker, in the order Flyway
uses, and writes the resulting schema to `db/schema.json`. The first run also adds a block to
`build.gradle.kts` (marked `// marlin:db-schema`) that passes the file to the annotation
processor. From then on the build checks every `@Table` record against it:

```text
Order.java:18: error: Order.customerEmail maps to column customer_email, which orders doesn't
have. Did you mean customer_mail? Name the column with @Column("..."), or add it in a new
migration and run `marlin db sync`.
```

| Check | Fails when |
| --- | --- |
| Table and columns | `@Table` or a component's column isn't in the schema (the closest name is suggested) |
| Types | The Java type can't hold the column's values: `BigDecimal` on `double precision`, `Instant` on `timestamp` without time zone |
| Nulls | A primitive (`int`, `long`) maps to a column that allows null |
| Required columns | A `NOT NULL` column with no default has no component, so every insert would fail |
| The id | `@Id` isn't the table's single-column primary key, or a `Long` id has no identity or default |
| `@Version` | Its column allows null |
| Generated columns | A component maps to a `generated always as` column, which inserts can't write |
| Postgres enums | A column is a `create type ... as enum`; marlin-data stores enums as text, so use text with a check constraint |
| Stored codes | An enum with numeric `@Stored` values maps to a text column, or one with text values maps to a number column |
| Indexes | An `@Index` or `@Unique` the table lacks, or has with other columns, order, method, uniqueness or predicate (predicates compared as Postgres prints them, ignoring case, spaces and brackets) |

A snapshot written before indexes were recorded skips the index checks with a warning until you
run `marlin db sync` again.

### `@Query` SQL

During the same sync, Postgres prepares every `@Query` with the parameter types the app sends
(a `String` goes as `character varying`, an `Instant` as `timestamp with time zone`) and
describes what it returns. The answers go into `db/schema.json`, and the build reports them at the
method:

```text
OrdersRepository.java:32: error: The @Query on OrdersRepository.since fails in Postgres: operator
does not exist: timestamp with time zone > character varying. ... Parameters are sent as :since
character varying. Fix the SQL, or give a parameter the Java type of what it's compared with,
then run `marlin db sync`.
```

- SQL Postgres rejects: a misspelled column (with Postgres' "Perhaps you meant" hint), a
  missing table, or a parameter whose Java type doesn't fit where it's used.
- Optional filters such as `(:name is null or name = :name)`: a null is sent without a type, so
  Postgres can't tell what `:name is null` compares. The sync prepares the query a second time
  as a null would arrive, and the build asks for a cast: `:name::text is null`.
- Results: the columns must cover the entity or the record's components by name (`as
  customer_email`, or `@Column` on the component), and their types must fit. `count(*)` is a
  `bigint`, so it reads into a `long`.

The short form (`@Query("status = :status")`) is checked as the select it becomes. Adding or
changing a `@Query` without a sync fails the build until you run `marlin db sync`, which compiles
the app first to read the queries.

Commit `db/schema.json`. The build doesn't need Docker or a database, and CI checks the same
snapshot. It records each migration's SHA-256, so adding, changing or removing a migration
without running `marlin db sync` fails the build:

```text
error: db/schema.json is out of date: V7__add_refunds.sql is new. Run `marlin db sync`, then
commit db/schema.json.
```

Use `--image postgres:16-alpine` to sync against the version you run in production; the default
is `postgres:17-alpine`. Without `db/schema.json` nothing is checked, and the build works as it
always has.

### Drafting migrations

Change the records first, then let Black Marlin write the SQL:

```bash
marlin g migration add_order_priority
```

With `db/schema.json` in the project, this compiles the app once with the schema checks turned
into SQL, so the draft fixes exactly what the build would report:

| The build would report | The draft writes |
| --- | --- |
| A table that doesn't exist | `create table`, with `primary key`, `not null`, defaults for `@Version` and timestamps, and a check listing an enum's values (its `@Stored` codes when it has them, in `smallint` when they're numbers) |
| A missing column | `alter table ... add column`, with a value for rows that already exist (`0`, `''`, `false`, `now()`, an enum's first value), or a comment when there's no sensible one |
| A column type that doesn't fit | `alter column ... type ... using` |
| A Postgres enum column | a change to `text` with a check |
| A primitive on a nullable column | `set not null` |
| A database-generated id without a default | an identity column that starts after the highest id |
| A `NOT NULL` column the record doesn't map | `drop not null`, with the `drop column` alternative in a comment |
| A foreign key a result shape needs | the key, with an index for a `List` |
| A declared `@Index` or `@Unique` the table lacks | `create [unique] index`, with its method, order and predicate; one declared differently is dropped and created again. A comment suggests `create index concurrently`, in a migration of its own, for large tables |

```sql
-- add_order_priority
-- Drafted by `marlin g migration` from the difference between the @Table records and db/schema.json.
-- ...

-- Order.priority: rows that already exist get 0.
alter table orders add column priority integer not null default 0;
```

Columns are `NOT NULL` unless the component has an annotation named `Nullable` (JSpecify's,
Jakarta's or your own). A primitive never holds null. Read the draft before you commit it: it
never drops a column or a table, and it doesn't write indexes other than the declared ones, or
foreign keys other than those shapes need. Then run `marlin db sync`, which applies it to a throwaway database,
and build. When the records already match, the migration is written empty for your own SQL, as
it is with `--empty` or without a snapshot. Problems a migration can't fix, such as an `@Id` that
isn't the primary key, still fail with their usual message.

## Seeding the dev database

`marlin seed` fills the dev database with made-up rows, so screens and queries have something to
show:

```bash
marlin seed                       # 10 rows in each table
marlin seed --count 50 --seed 42  # the same 50 rows every time
marlin seed --only orders,order_lines
```

It builds the app and starts it with the dev profile as far as its migrations, then runs the
app's seeders and fills the tables of its `@Table` records, parents first, and the many-to-many
tables between them. Then the app exits without opening its port. It prints the seed it used, so
you can pass `--seed` to get the same rows again.

```text
Ran AdminAccountSeeder
Seed 48213 (pass --seed 48213 for the same rows again)
  customers    10 rows
  orders       10 rows
  order_lines  10 rows
```

The rows follow what the build and the database know:

- **Types and sizes:** a `varchar(20)` gets at most 20 characters, a `numeric(6, 2)` fits, and
  columns the database fills (identity columns, sequences, generated columns) are left to it.
  Column names pick the kind of value: `email` gets an address at `example.com`, `phone` a
  555 number, `city`, `price`, `quantity` and `birth_date` something that fits.
- **Enums:** an enum column holds one of the enum's constants, or one of its `@Stored` codes.
  Postgres enum types and their labels work too.
- **Unique values:** `@Unique` columns, unique indexes and primary keys get values that aren't in
  the table yet, so seeding twice adds rows.
- **Relations:** a foreign key points at a row of its parent, which is filled first. With
  `--only`, the parents need rows already.
- **Markers:** `@TenantId` columns get `--tenant` (default `default`), `@CreatedBy` gets
  `marlin-seed`, `@DeletedAt` stays empty so the rows aren't hidden, and `@UpdatedAt` comes after
  `@CreatedAt`. `@Encrypt` columns are encrypted with the app's keys, and their blind index
  matches, so `findByTaxId` finds a seeded row.

Marlin's own tables, such as accounts, the outbox and flags, are never filled, and nor is the
Flyway history.

### Seeders

For rows the app needs by name, such as an admin account or a product catalogue, write a seeder:

```bash
marlin g seed admin-account
```

It writes `seed/AdminAccountSeeder.java`, and the first time, `seed/SeedModule.java`, which
imports the module that provides your `Db`. `marlin seed` runs every seeder, lowest `order()`
first, before it makes up rows, so made-up orders can belong to your known customers.

```java
@Injectable
public class AdminAccountSeeder implements Seeder {

    private final Db db;

    public AdminAccountSeeder(Db db) {
        this.db = db;
    }

    @Override
    public void seed() {
        db.update("insert into customers (id, email, name) values (?, ?, ?) on conflict do nothing",
            UUID.fromString("00000000-0000-0000-0000-000000000001"), "admin@example.com", "Admin");
    }
}
```

`marlin seed` can run again on the same database, so write rows that can be inserted twice.
`--no-rows` runs only the seeders, and `--skip <table>` leaves out a table a seeder fills.

`marlin seed` refuses the prod profile. Another profile, such as `--profile staging`, seeds the
database that profile points at.

## Transactions

Repository calls join the current transaction, so a `@Transactional` service method that calls
several repositories commits or rolls back all of them together. See
[transactions](interceptors.md#transactions).

## Coming next

MySQL behind the same API, as ADR 0014 (`docs/adr/0014-compile-time-data-layer.md` in the
repository) plans, and `@Cached` reads backed by Redis (ADR 0016). After that, in this order
(ADR 0041): aggregates, conditions on related rows and Postgres operators in `select()`;
pgvector; PostGIS points; typed calls to stored procedures; and composite primary keys. Until
then, a `@Query` does each of these, checked against Postgres at build time.
