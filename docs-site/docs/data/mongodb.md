---
title: MongoDB
---

# MongoDB

`marlin-mongo` gives MongoDB its own data module, separate from the SQL repositories in
`marlin-data`. A Java record is the document shape. The build writes its codec, validator and
repository as readable Java source; the app uses the official synchronous MongoDB driver on
virtual threads.

Add the capability with:

```sh
marlin add mongo
```

This adds `marlin-mongo`, a `mongo:` config block, `.env.example` values and `mongo/MongoModule`.
The module provides `Mongo` from `mongo.url` and `mongo.database`.

## Documents

Annotate a record with its collection name. `@Id` always maps to MongoDB's `_id` field; ObjectId
and UUID ids are generated when left null, while string ids must be supplied.

```java
@Document("orders")
@Index(value = {"status", "createdAt desc"}, name = "status_created")
public record Order(
    @Id ObjectId id,
    @Unique @NotBlank String email,
    Status status,
    @Index(expireAfter = "30d") Instant createdAt,
    @DeletedAt Instant deletedAt,
    Address shipping,
    List<String> tags) {}

public record Address(String city, int postalCode) {}
```

Record fields map to fields with the same name. `@Field("postal_code")` overrides that name.
Nested records become embedded documents, lists become BSON arrays, enums are stored by name,
UUIDs and local dates by their string form, instants as BSON dates, and `BigDecimal` as Decimal128.
Unsupported field types fail the build with a suggested fix.

The generated codec validates values with Marlin's generated validator before writes. It also
generates a MongoDB `$jsonSchema` validator from the record, which `Mongo` applies when the
repository is wired. This protects writes from other clients too.

## Repositories

Extend `CrudRepository<Document, Id>` and list the repository as a module provider:

```java
@Repository
public interface Orders extends CrudRepository<Order, ObjectId> {
    Optional<Order> findByEmail(String email);
    List<Order> findByStatusAndCreatedAtAfter(Status status, Instant createdAt);
    Page<Order> findByStatus(Status status, PageRequest page);
}
```

The build writes `Orders_Impl` and injects `Mongo`. CRUD operations include `findById`,
`findAll`, `findAll(PageRequest)`, `count`, `existsById`, `insert`, `insertAll`, `update` and
`deleteById`. `getById` returns 404 when the document does not exist; `update` replaces an
existing document and returns 404 if it is missing. Duplicate ids and unique values return 409.

Derived finders support exact matches, multiple `And` conditions, `After`, `Before`, `GreaterThan`,
`LessThan`, `GreaterThanEqual`, `LessThanEqual` and `In`. They return `Optional<T>`, `List<T>` or
`Page<T>`. Unknown component names, wrong parameter types and unsupported return types fail the
build. `PageRequest` can sort by a record component name; pages use `_id` as a stable tie-breaker.

An index serves a sort only if it holds the same keys in the same order. A list sorts by exactly
the keys you give `orderBy`, so `@Index({"status", "createdAt desc"})` serves
`where(status).orderBy(createdAt.desc())`. A page adds `_id` after your keys, in the last key's
direction, so that every page sees the same order. For pages that stay fast on a large
collection, end the index with the id: `@Index({"status", "createdAt desc", "id desc"})`.
Without it, MongoDB reads and sorts every match to return one page.

## Typed filters and queries

The processor generates an `Order_` metamodel from the record. Its properties accept the declared
Java type, so a field name or value type mistake fails compilation:

```java
// orders is the Orders repository above, injected where you use it
List<Order> open = orders.select()
    .where(Order_.status.eq(Status.OPEN))
    .orderBy(Order_.createdAt.desc())
    .limit(50)
    .list();
```

`select()` also supports `first()`, `count()`, `exists()`, `skip()`, and `page(PageRequest)`. Filter
properties provide equality, comparisons, `in`, `notIn`, null and presence checks; filters compose
with `and`, `or` and `not`.

For MongoDB filters that need operators beyond the builder, use `@Query`. Bind method arguments as
`?0`, `?1`, and so on; they are passed as BSON values rather than inserted into the query text.
The processor parses the filter, checks its field paths and verifies every placeholder and method
argument. Queries return `List<Order>`, `Optional<Order>` or `Page<Order>`.

```java
@Repository
public interface Orders extends SoftDeleteRepository<Order, ObjectId> {
    @Query("{ status: ?0, createdAt: { $gte: ?1 } }")
    List<Order> findSince(Status status, Instant createdAt);

    @Aggregate({"{$match: {status: ?0}}", "{$sort: {createdAt: -1}}"})
    List<Order> recent(Status status);
}
```

`@Aggregate` accepts MongoDB pipeline stages and returns a list of the document record or
`org.bson.Document`. The build parses stages, checks placeholders and checks source document paths
where they can be inferred. The database still validates stage behavior at runtime, and grouped or
projected results do not get a generated Java result schema.

## References, audit, deletion and tenancy

Use `@Ref(Customer.class) Customer customer` to store the customer's `_id` and load the related
record when a repository returns an order. Repository reads batch each reference field with one
`$in` query for the result set. The referenced record must already have an id; reference writes do
not cascade. References to tenant-scoped or soft-deleted records are checked on writes and loaded
only when visible in the current scope. Direct driver decoding does not perform reference loading.

`@CreatedAt` and `@UpdatedAt` accept `Instant` or `Date` and are set on insert and update;
`@CreatedBy` and `@UpdatedBy` accept `String`, `UUID` or `Long` and use the current request subject
when one is available. `@Version` accepts `int` or `long`, starts at zero and increments on update.
An update from an old version returns 409.

For soft deletion, add a nullable `@DeletedAt Instant` and extend `SoftDeleteRepository`. Normal
repository reads hide deleted records. `restoreById` restores one and `purgeById` physically removes
one. Use `select().withDeleted()` for an intentional read that includes deleted records.

For tenant-scoped documents, add a `@TenantId` component and provide `MongoTenants` from the module:

```java
@Provides
static MongoTenants mongoTenants() {
    return MongoTenants.fromClaim("tenant");
}
```

The claim must come from the verified principal. `MongoTenants.from(...)` can use an app's own
request-to-tenant mapping. Repository operations add the tenant predicate automatically. Jobs can
use `mongoTenants.runAs(tenantId, ...)`; `acrossTenants(reason, ...)` makes an audited all-tenant
read scope, while writes still require one tenant.

## Transactions

`@Transactional` methods use MongoDB sessions through the existing transaction processor. MongoDB
transactions require a replica set; Marlin checks this when a transactional provider is created and
reports the replica-set setup fix if the server is standalone. `marlin add docker` and the
development Kubernetes overlay configure a one-node replica set, and tests started by
marlin-testcontainers run on one too.

An app can use Postgres and MongoDB together. When a module can see both a `Db` and a `Mongo`,
name the store a class's transactions run on; the build asks for it and names both choices:

```java
@Transactional(Mongo.class)
public class OrderHistory {
    // every transactional method here runs in a MongoDB transaction
}
```

A class runs its transactions on one store, and one transaction can't span both: put the methods
for each store in a class of their own. Where both must change together, record the change in one
store and apply it to the other afterwards, as the Kafka outbox does.

## Indexes

Declare indexes on a record or component. A component `@Unique` creates a single-field unique
index; a type-level annotation can name a compound index.

```java
@Document("sessions")
@Index(value = {"tenantId", "createdAt desc"})
public record Session(
    @Id ObjectId id,
    @Unique String token,
    String tenantId,
    @Index(expireAfter = "30d") Instant createdAt) {}
```

`@Index` supports `unique`, `where` (a MongoDB partial-filter JSON object), `name` and
`expireAfter`. TTL durations accept values such as `30d`, `12h` and `PT30M`; MongoDB applies TTL
indexes to date fields. Index component names and TTL settings are checked at build time.

Indexes and the generated validator are applied once at startup, after migrations and before the
app accepts requests. So a migration can fix data that a new index or validator would refuse, such
as removing duplicates before a new `@Unique`; if duplicates remain, startup stops and says so.

Creating collections, applying validators and building indexes needs the `dbAdmin` role, or the
`createCollection`, `collMod` and `createIndex` actions. If the app's database user doesn't have
them, and an administrator applies validators and indexes instead, turn this step off:

```yaml
mongo:
  collections:
    apply: false
```

At startup the app then logs which collections it didn't apply. Repositories still work, and
MongoDB creates a collection on its first insert.

## Encrypted fields

`@Encrypt` stores a `String` or `byte[]` component encrypted with AES-256-GCM. It works without
MongoDB's own client-side encryption, so there's no native library and no Atlas or Enterprise
edition to set up.

```java
@Document("patients")
public record Patient(
    @Id ObjectId id,
    String name,
    @Unique @Encrypt(searchable = true) String nationalId,  // found by exact value
    @Encrypt byte[] scan) {}                                // never searched
```

- The generated codec encrypts in `toDocument` and decrypts in `fromDocument`, with the keys the
  `Mongo` holds. Generated code never holds a key. MongoDB sees a base64 string, and the
  validator expects one. The record's own constraints, such as `@Size`, check the plain value
  before it's encrypted.
- Each value is bound to its `collection.field`, so a value copied into another field or
  collection fails to read instead of reading as the other's.
- `searchable = true` also stores a keyed hash in `<field>_idx`. `findByNationalId`,
  `findByNationalIdIn`, `Patient_.nationalId.eq(...)` and `.in(...)` compare hashes, and an
  `@Index` or `@Unique` on the field goes on the hash. The hash shows which documents share a
  value, so add it only to fields you look up.
- The build refuses what can't work on ciphertext: other finder suffixes (`GreaterThan`, `After`
  and the like), `@Query` and `@Aggregate` templates that name the field, an index on a field that
  isn't searchable, and `@Encrypt` on an `@Id`, `@Ref`, system field or embedded record.
  `Patient_.scan` has only `isNull` and `isNotNull`. Sorting by an encrypted field answers 400.

The keys are the app's `marlin.encryption` keys, the same ones
[encrypted columns](encrypted-columns.md) use. `Mongo.builder().fromConfig(config)` reads
them, and the test profile makes random ones. An app with encrypted fields and no keys stops at
startup and names the command:

```bash
marlin secrets set marlin.encryption.keys.k1 --generate --profile prod
# for searchable fields
marlin secrets set marlin.encryption.index-key --generate --profile prod
```

Encrypted values decrypt through generated repositories and `@OnChange` listeners. A typed driver
collection (`mongo.collection(name, Patient.class)`) can't decrypt, and says so. The Dev UI marks
encrypted fields, and its document browser shows them as stored.

### Encrypting values already stored

Add `@Encrypt` to the component, then generate a migration for the field:

```bash
marlin g mongo-migration encrypt-national-ids --encrypt patients.nationalId
```

It calls `MongoEncryption.encryptExisting`, which encrypts plain values in batches of 500 (and
writes their hashes when the field is searchable) and skips values that already decrypt.
Migrations run before the app listens, so requests never see a plain value. Deploy the migration
together with the `@Encrypt` change, because instances still on the old code would write plain
values.

### Rotating keys

Add the new key, make it primary (`marlin.encryption.primary: k2`) and restart. New values use it
and old ones still decrypt. Then move the old values, in a migration or a one-off job:

```java
// mongo is the Mongo that MongoModule provides, injected into the job
mongo.withKeys(() -> MongoEncryption.reencrypt(
    mongo.database().getCollection("patients"), "nationalId"));
```

It returns how many values it rewrote; once it returns 0 for each encrypted field, remove the old
key. After changing `index-key`, `MongoEncryption.reindex` rewrites the hashes; lookups miss
documents until it finishes.

## Configuration and local development

The generated defaults use `MONGO_URL` and `MONGO_DATABASE`:

```yaml
mongo:
  url: ${MONGO_URL:mongodb://localhost:27017/?directConnection=true}
  database: ${MONGO_DATABASE:shop}
```

`marlin add docker` writes a MongoDB service for local development. Its one-node replica set is
initialized for transaction support. The development Kubernetes overlay also includes a one-node
replica set; production should use a managed MongoDB deployment.

With `marlin-testcontainers` on the test classpath and `mongo.url` configured, `MongoTestResource`
starts one MongoDB replica set for the test JVM and overrides `mongo.url` and `mongo.database`. Set
`marlin.test.mongo.enabled: false` in `application-test.yml` to disable it.

## Migrations

Use one public migration class for each database change. `marlin g mongo-migration add-order-status`
creates the next numbered class in `src/main/java/<base-package>/migrations`; it adds
`marlin-mongo` when the project does not already have it.

```java
package com.example.shop.migrations;

import com.mongodb.client.MongoDatabase;
import dev.blackmarlin.mongo.Migration;
import dev.blackmarlin.mongo.MongoMigration;
import org.bson.Document;

@Migration(version = 1, description = "create order status index")
public final class V1CreateOrderStatusIndex implements MongoMigration {
    @Override
    public void migrate(MongoDatabase database) {
        database.getCollection("orders").createIndex(new Document("status", 1));
    }
}
```

The annotation processor checks the version, description, implementation and constructor, then
generates the migration registry and a SHA-256 checksum of each compiled migration class. At startup, migrations
run in ascending version order before the server accepts requests. Applied versions, descriptions,
checksums and timestamps are stored in `marlin_migrations`. Each repository's indexes and validator
are applied after the migrations, so a migration sees the data before them. A changed or missing applied migration
stops startup and tells you to restore it; add a new version for later changes.

If a migration fails, Black Marlin leaves it unrecorded and startup fails. MongoDB does not make
arbitrary migration operations transactional, so make operations safe to repeat if a process might
stop after changing data but before writing history. Multiple app instances serialize startup
migrations through `marlin_migration_lock`. If an instance is terminated while holding that lock,
verify no migration is still running before removing its stale `runner` document. Set
`marlin.mongo.migrations.enabled: false` to skip migrations for a controlled maintenance window.

## Reacting to changes

Put `@OnChange` on a method of a provider to run it each time a collection changes. It reads
MongoDB's change stream, so it sees every write, whether it came from a repository, the raw
driver, another app or `mongosh`:

```java
package com.example.shop.orders;

import dev.blackmarlin.mongo.DocumentChange;
import dev.blackmarlin.mongo.DocumentChange.Operation;
import dev.blackmarlin.mongo.OnChange;

public class OrderAudit {
    private final AuditLog log;

    public OrderAudit(AuditLog log) {
        this.log = log;
    }

    @OnChange(Operation.UPDATE)
    public void statusChanged(DocumentChange<Order> change) {
        if (change.changedFields().contains("status")) {
            log.record(change.id(), change.document().status(), change.at());
        }
    }
}
```

List the class in a module's `providers`. The build checks that the method is public, not static,
returns `void` and takes one `DocumentChange` of a `@Document` record. If no module lists the
class, the build warns that the method never runs.

A `DocumentChange<T>` carries:

- `operation()`: `INSERT`, `UPDATE`, `REPLACE` or `DELETE`. `@OnChange` with no value runs for all
  four; name some to run for those only.
- `id()`: the document's id, as the record's `@Id` type, for every operation.
- `document()`: the document as it is when the change is read, with `@Ref` targets loaded. It's
  null after a delete, and after an update of a document deleted since. A later write can show in
  it, so read `changedFields()` to see what this change did.
- `changedFields()`: the stored field names an update set or removed; empty for the others.
- `at()`: when the server made the change.

Tenant scoping and soft delete don't apply here: the listener sees every tenant's documents, and a
soft delete arrives as an `UPDATE` whose `changedFields()` includes the `@DeletedAt` field.

### Delivery

- **At least once.** After the method returns, the listener's position is saved in
  `marlin_change_streams` under its name. After a restart it resumes from there, so a change that
  was being handled when the app stopped arrives again. Write listeners that can see a change
  twice.
- **The first run.** A listener with no saved position starts from when the app started, before
  it took requests, so it sees every write made after that. Writes from before aren't replayed.
- **Retries.** A method that throws is called again after 1 s, then 2 s, up to `attempts` calls
  (default 3, set with `@OnChange(attempts = 5)`). After the last one the change is logged as an
  ERROR and skipped, and the listener goes on to the next change.
- **One instance at a time.** With several instances of the app, each listener runs on one of
  them, which holds a lease in `marlin_change_streams`. On a normal shutdown it gives the lease up and another
  instance takes over at once; if it crashes, another takes over when the lease lapses.
- **Names.** The position is saved under `ClassName#method`. Renaming the class or the method
  starts the listener again from now; set `@OnChange(name = "order-audit")` to keep the name
  stable. Two listeners can't share a name: the build refuses it.
- **The oplog.** MongoDB keeps changes for as long as its oplog has room. A listener stopped for
  longer than that can't resume: it logs an ERROR and starts again from now.

Change streams need a replica set, which `marlin add docker` and `marlin add mongo` set up. On a
standalone server, an app with listeners stops at startup and says so.

| Key | Default | Meaning |
| --- | --- | --- |
| `marlin.mongo.changes.enabled` | `true` | `false` runs no listeners on this instance; another instance with them on takes their leases. |
| `marlin.mongo.changes.lease` | `30s` | How long an instance holds a listener without renewing; it renews at a third of this. |

To tell other services about a change, publish an event from the listener with marlin-kafka's
`Events`. To publish exactly what a transaction committed, publish inside the transaction instead:
with Kafka on MongoDB, the event goes through the [outbox](../microservices/kafka.md#on-mongodb) in that
transaction. A change stream sees every writer but can't be part of the transaction that wrote.

## Current scope

The built MongoDB scope includes generated codecs and validators, CRUD, derived finders, paging,
indexes, typed filters, checked `@Query` and aggregation templates, batched references, audit and
soft-delete fields, tenant scoping, optimistic locking, replica-set transactions and numbered
startup migrations, [encrypted fields](#encrypted-fields), and the Dev UI's
[Documents section](../fundamentals/dev-mode.md#mongodb-documents) with a read-only document browser, [`@OnChange` listeners](#reacting-to-changes) on change streams, and
marlin-kafka's [outbox in MongoDB](../microservices/kafka.md#on-mongodb).

## Testing

Tests get their own MongoDB replica set (see [above](#configuration-and-local-development)), so
repositories and transactions are tested against the real thing:

```java
package com.example.mongo1.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.mongo1.AppModule;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.testing.MarlinTest;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OrdersTest {

    private static final Instant NOON = Instant.parse("2026-12-26T12:00:00Z");

    @Test
    void storesFindsAndRejectsADuplicateEmail(Orders orders) {
        Order order = orders.insert(new Order(null, "ada@example.com", Order.Status.OPEN,
            NOON, List.of("books")));

        assertNotNull(order.id());
        assertEquals(order, orders.findByEmail("ada@example.com").orElseThrow());
        var duplicate = assertThrows(HttpStatusException.class, () -> orders.insert(
            new Order(null, "ada@example.com", Order.Status.OPEN, NOON, List.of())));
        assertEquals(409, duplicate.status());
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Data MongoDB | NestJS with Mongoose | Black Marlin |
| --- | --- | --- |
| A `@Document` class | A `@Schema()` class and `SchemaFactory` | A `@Document("orders")` record |
| `MongoRepository<Order, String>` | `@InjectModel(Order.name)` and a `Model<Order>` | `@Repository interface Orders extends CrudRepository<Order, ObjectId>` |
| `@Query("{ status: ?0 }")` | `model.find({ status })` | `@Query("{ status: ?0 }")`, parsed and checked when you build |
| `Criteria` and `Query` | Query helpers | `select()` with the generated `Order_` properties |
| `@Indexed`, `@CompoundIndex` | `@Prop({ index: true })`, `schema.index(...)` | `@Index`, `@Unique`, created at startup |
| Mongock or mongock-style migrations | `migrate-mongo` | Numbered migrations, run at startup |
| `MongoTemplate` change streams | `model.watch()` | `@OnChange`, with one instance per listener |

## When it fails

**A finder that names a field the document doesn't have**:

```text
Orders.java:12: error: findByEmial refers to 'emial', which isn't a component of Order
  (did you mean email?). Components: id, email, status, createdAt, tags. Join conditions
  with And, each a component with an optional After, Before, GreaterThan, LessThan,
  GreaterThanEqual, LessThanEqual or In.
```

**A `@Query` placeholder with no argument**:

```text
Orders.java:17: error: MongoDB query placeholder ?1 has no method argument. Add it or
  remove the placeholder.
```

**MongoDB can't be reached**: repositories throw `MongoDataException`, a `DatabaseException`,
and the request answers 503 with `Retry-After`. See [What Marlin's exceptions answer](../overview/errors.md#what-marlins-exceptions-answer).

## Related pages

- [Entities](entities.md): the Postgres side, in marlin-data
- [Kafka](../microservices/kafka.md#on-mongodb): the outbox in MongoDB
- [Dev mode](../fundamentals/dev-mode.md#mongodb-documents): browsing documents
