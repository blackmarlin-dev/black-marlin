# 0047. MongoDB in its own module, marlin-mongo

**Status:** accepted; M1–M3 built · **Date:** 2026-12-21 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0041](0041-indexes-unique-and-many-to-many.md), [0042](0042-dev-ui-data-section.md)

## Context
Marlin's audience includes NestJS teams, and many of them use MongoDB through Mongoose: a schema
per collection, validation, indexes, `populate()`, timestamps and soft-delete plugins, and
middleware hooks. Marlin supports Postgres only ([0014](0014-compile-time-data-layer.md)); the
roadmap lists MySQL behind the same data API, and nothing for documents.

marlin-data can't simply gain a MongoDB mode. Its checks rest on SQL: `marlin db sync` snapshots
the Postgres schema into `db/schema.json`, the processor checks generated and hand-written queries
against it, Flyway applies SQL migrations, and the Dev UI console runs SQL. MongoDB has no fixed
schema to snapshot, a different query language, and transactions only on a replica set. One API
over both would hide those differences or weaken both.

## Decision
MongoDB support goes in its own module, `marlin-mongo`, on the official synchronous Java driver
(blocking is fine: requests run on virtual threads). It borrows marlin-data's annotations and
habits where they mean the same thing, and doesn't pretend to be SQL.

### Documents
- A `@Document("orders")` record is the collection's schema. Fields map to document fields, a
  nested record to an embedded document, a list to an array; `@Id` is an `ObjectId` or a type
  of the app's choosing.
- **The build writes a codec per record** (a readable `Order_Codec` implementing the driver's
  `Codec<Order>`), registered by the generated wiring. The driver's reflection-based POJO codec
  isn't used.
- Validation is Marlin's usual generated validation. The build also writes a `$jsonSchema`
  validator from the record, which `marlin-mongo` applies to the collection, so the database
  refuses documents that other tools write wrongly.
- `@Index` and `@Unique` mean what they mean in marlin-data (fields, order, partial), plus TTL
  indexes (`@Index(expireAfter = "30d")`). A duplicate in a unique index answers 409 naming the
  field, as in marlin-data.
- `@CreatedAt`, `@UpdatedAt`, `@CreatedBy`, `@UpdatedBy`, `@DeletedAt`, `@TenantId` and
  `@Version` (optimistic locking) work as in marlin-data.

### Repositories
- `@Repository` interfaces get generated implementations: `CrudRepository` methods, derived
  finders (`findByEmail`, `findByStatusAndCreatedAtAfter`), paging with `Page` and `Slice`, and
  a typed filter builder whose field names are generated from the record, so a typo fails the
  build.
- `@Query("{ status: ?0 }")` and aggregation pipelines are checked for field names against the
  records; there's no database to check them against.
- **References:** a field marked `@Ref(Customer.class)` loads related documents in one batched
  `$in` query per list, as `populate()` does, never one query per document.
- No hidden hooks: what Mongoose does in `pre('save')` goes in the service or an interceptor.

### Transactions, changes and tools
- `@Transactional` works on a replica set. On a standalone server the app refuses to start
  with a transactional method and says to run a one-node replica set (what `marlin add mongo`
  sets up).
- Changes to indexes, validators and data go in numbered migration classes run at startup and
  recorded in a `marlin_migrations` collection, the way Flyway records SQL files.
- `marlin add mongo`: the module, a `mongo.*` config block, a MongoDB service in `compose.yaml`
  and `k8s/` started as a one-node replica set, and a health check. `marlin remove mongo` undoes
  it.
- The Dev UI's Data section lists each `@Document`, its indexes and each repository method with
  the filter it sends; the console browses documents and runs read-only filters, with the same
  dev-only and local-only rules as the SQL console.
- `@MarlinTest` starts MongoDB through marlin-testcontainers.
- Postgres and MongoDB can be used in one app: `Db` and the MongoDB client are different types.

## Phases
1. **M1 (built):** `@Document` records with generated codecs, the client from config, `CrudRepository`,
   derived finders, paging, `@Index`/`@Unique` and the generated validator, `marlin add mongo`.
2. **M2 (built):** typed filters and checked `@Query`/aggregations, `@Ref` loading, audit fields,
   soft delete, tenancy, `@Version`, transactions.
3. **M3 (built):** numbered startup migrations, the Dev UI documents section with its read-only
   browser, `@OnChange` listeners on change streams, and marlin-kafka's `MongoOutbox`.

## As built

M1 and M2 are implemented in `marlin-mongo`. M1 provides generated codecs and JSON Schema
validators, CRUD and derived `findBy` implementations, paging, indexes including unique and TTL,
configuration, health checks and a MongoDB Testcontainers resource. M2 adds a generated component
metamodel and typed filters, checked `@Query` and `@Aggregate` templates, eager batched `@Ref`
loading, timestamps and subject audit fields, soft deletion, tenant scoping, optimistic versions
and the existing `@Transactional` integration. A reference to a tenant-scoped or soft-deleted document must point at one
that's visible (same tenant, not deleted) when it's written, and is loaded only when visible. The processor writes readable
repository and codec source; it does not inspect records at runtime.

The M2 query checker validates Extended JSON syntax, field paths it can infer from the document,
placeholder indexes and that method arguments are used. It cannot validate a query against the
live database. Aggregation output shapes are not generated. Repository reads batch each direct
reference component; reference decoding through the raw driver does not hydrate references.
Transactions need a replica set, and MongoDB and SQL transactions do not span stores. `marlin add
docker` and the development Kubernetes overlay configure a one-node replica set. M3 migrations use
numbered `@Migration` classes, generated service registrations and class checksums, ordered before
the app listens and recorded in `marlin_migrations`; changed or missing applied migrations stop
startup. The Dev UI documents section and change stream listeners are built (see below).

### Corrections after review (2026-12-22)
- Repositories declare their validator and indexes while the app is wired; they're applied after
  migrations and before the app listens (or on a repository's first use outside an app), so a
  migration can fix data a new unique index would refuse. Duplicates left behind stop startup
  with that fix.
- `MongoTenants` is a `DataScope`, so `@Cached` entries and Kafka events are kept per tenant. With
  marlin-data's `Tenants` too, `DataScope.combine` keys them by both.
- A module that sees both `Db` and `Mongo` names the store: `@Transactional(Mongo.class)`
  (failing-build tests cover the ambiguous, mixed and non-`Transactions` cases).
- A list component that isn't required may be null in the generated validator, as in the record.
- A duplicate in `insertAll` answers 409 naming the field, like `insert`.
- Tests run on a one-node replica set, so transactions are tested; the processor depends on the
  BSON library only, to parse query templates.

## Not doing
- Mongoose's API itself, or a schema written outside Java: the record is the schema.
- Lazy loading, proxies or an object cache: documents are records, loaded when asked for.
- Making marlin-data's SQL repositories work on MongoDB, or the reverse.
- GridFS: files go through marlin-storage.

## Consequences
- NestJS teams coming from Mongoose keep MongoDB and gain build-time checks for field names,
  generated codecs and the database enforcing the record's shape.
- The checks are weaker than marlin-data's: they cover what the code says, not what's already
  in the collection.
- A second data module to maintain, with its own tests in CI against a MongoDB replica set.
- Whether this comes before or after MySQL depends on what users ask for after the launch.

### Dev UI documents section (2026-12-22)
- The processor writes `META-INF/marlin/marlin-mongo.json`: each `@Document` record's collection,
  stored fields and markers, indexes and validator, and each repository method's kind and the
  filter or pipeline it sends. `MongoDevFeature` serves it at `/_marlin/api/mongo` when the Dev UI
  and `marlin.dev.data.enabled` are on, and the Dev UI shows it as a **Documents** section beside
  Data, rather than inside it, since its views (fields, filters, pipelines) differ from tables and SQL.
- The browser is read-only rather than a console: a filter and sort on one declared collection, a
  capped page, a server-side time limit, and no `$where`, `$function` or `$accumulator`. It has
  the SQL console's rules: `marlin.dev.documents.enabled`, dev profile only (on elsewhere, the app
  doesn't start), this machine only, and the `X-Marlin-Dev` header. With it on, the section also
  shows each collection's size and whether each declared index is built.
- The this-machine check moved to core (`LocalRequests`) so marlin-data and marlin-mongo share one.

### Change streams (2026-12-22)
- `@OnChange` on a provider method runs it for changes to one `@Document` collection: one
  `DocumentChange<T>` parameter with the operation, the id, the document read after the change
  (null after a delete) with `@Ref` targets loaded, the changed field names and the server time.
  The processor checks the method and writes one `ChangeStreams.listen(...)` line in the module's
  wiring, as it does for queue workers; no scanning at runtime.
- `MongoChangeFeature` starts one virtual thread per listener before the app listens and stops them
  on shutdown. Delivery is at least once: the resume token is saved in `marlin_change_streams`
  after the method returns. A method that throws is retried with backoff up to `attempts`, then
  logged and skipped, so one bad change doesn't stop the listener.
- The same document holds a lease, so with several instances each listener runs on one; a clean
  shutdown gives it up at once. We chose a lease in MongoDB over a separate lock module because
  the listener's position and its owner change together.
- Changes aren't published to Kafka on their own: a listener that wants that calls `Events`. Change
  streams see every writer, which an outbox doesn't, but they can't be part of the writing
  transaction, so the outbox stays the way to publish exactly what a transaction committed.
- Not doing: listeners on a whole database or on several collections, a pipeline per listener,
  and pre-images (`fullDocumentBeforeChange`), which need collection options set per collection.
  They can come later if users ask.

### The outbox on MongoDB (2026-12-22)
- marlin-kafka's `MongoOutbox` implements the existing `Outbox` interface with `compileOnly`
  marlin-mongo, as `DatabaseOutbox` does with marlin-data. `events.publish` in a `@Transactional`
  method writes to `marlin_outbox` through the transaction's session; `Mongo.session()` became
  public for this, and for raw driver calls that should join the transaction.
- The relay holds a lease in `marlin_outbox_lease` rather than a lock, renewed with each batch and
  given up on shutdown. `Outbox.Entry` ids are `long`, so the relay numbers events from a counter
  in the lease document when it first reads them. A counter written by the publishing
  transactions would make concurrent ones conflict.
- `marlin add kafka` writes a `MongoOutbox` when the app has MongoDB and not Postgres; with both,
  it keeps the Postgres outbox.
- Change stream listeners start from when the runner started when they have no saved position,
  and the runner starts before the app listens, so a first run misses nothing the app writes.
  `DocumentChange.id()` is in the record's `@Id` type (the codec converts it), so a UUID id is a
  UUID for deletes too. Both came from a trial app built with `marlin new`.
