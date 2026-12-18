# 0014. A data layer generated at build time and checked against the schema

**Status:** accepted; phase A built (A1–A3), phase B built (B1–B2), phase C built (C1), phase D built · **Date:** 2026-12-17 · Narrows the vision's "no ORM" non-goal

## Context
Developers on TypeORM and Spring Data JPA hit the same problems: typos in columns and queries
found at runtime, N+1 queries from lazy loading, hidden dirty checking and flush order,
over-fetching, schema drift, and slow startup or hostile native builds from runtime metamodels
and reflection. The vision ruled out an ORM because the classic design brings that runtime magic.
Marlin already generates readable code at build time, which removes the cause.

## Decision
`marlin-data` grows a data layer, Postgres first, with no sessions, proxies, lazy loading or
reflection. `Db` stays as the raw-SQL escape hatch.

- **Schema checked at build time.** `marlin db sync` applies the migrations to a throwaway
  Postgres and writes `db/schema.json`, which is committed. The processor checks entities,
  generated queries and `@Query` SQL against it. Postgres describes each SQL query's parameter and
  result types. A stale snapshot fails the build with the fix.
- **Entities are records**, with `@Table`, `@Id`, `@Version` and `@CreatedAt`.
- **Three query styles:** method names (`findByStatus`), checked `@Query` SQL with generated mappers,
  and a typed builder with keyset pagination.
- **The result shape decides what loads.** A record such as `OrderDetails(Order, Customer, List<OrderItem>)`
  is loaded with one batched query per level. Relations come from foreign keys in the snapshot;
  ambiguous ones need `@Via`.
- **`@QueryBudget(n)` on routes:** going over it fails tests, warns in dev and is a metric in production.
- **`marlin g migration`** drafts SQL from the entity–schema diff. It never alters a database itself.

## Plan
A: entities, CRUD, method names, builder, mappers. B: schema snapshot and checks. C: result shapes.
D: migration drafts. E: query budgets, dev-UI query timeline, soft delete, audit columns.
It starts after the Helidon engine and the security work.

## Consequences
- If it compiles, queries match the schema and each request runs a predictable number of queries.
- `marlin db sync` needs Docker; CI runs it, and the committed snapshot keeps builds offline.
- Speed is compared with Spring Data JPA/Hibernate and hand-written JDBC in `benchmarks/`
  before anything is claimed.

## Decisions for phase A (2026-12-18)
- Repositories are interfaces with a generated implementation.
- Writes are explicit: `insert` and `update` (and `upsert`), never one `save` that guesses.
- No cascading writes.
- Multi-tenancy now, not later.
- Postgres only; MySQL, if it comes, follows phase C behind the same API.
- From Quarkus Panache, the ergonomics on repositories (a condition-only `@Query`, `Page`/`Sort`,
  `count`, `findFirst`). Not active record: it needs bytecode enhancement or global state.

## As built (A1)
- Annotations in `dev.blackmarlin.data`: `@Table`, `@Id`, `@Version`, `@CreatedAt`, `@UpdatedAt`,
  `@TenantId`, `@Json`, `@Column`, `@Repository` and `@Query`, all with CLASS retention. The
  processor reads them by name; `RepositoryGenerator` writes `<Repository>_Impl` beside the
  interface, and the wiring creates it with `Db` (and `Tenants` for tenant-scoped entities).
- `CrudRepository<T, ID>`: `findById`, `getById` (404), `findAllById`, `findAll` (plain, `Sort`,
  `PageRequest`), `count`, `existsById`, `insert`, `insertAll`, `update`, `upsert`, `deleteById`.
  `update` writes every column except id, tenant and creation time, and with `@Version` adds
  `and version = ?`; no row means 409 if it exists (stale) else 404. Constraint violations
  (23505, 23503, 23514) become 409 naming the constraint.
- Null UUID ids get a UUIDv7 (`Ids.uuidV7()`); null boxed ids are left to the database.
  `insertAll` sends multi-row `insert ... returning`, chunked to stay under 30,000 parameters;
  ids must be all given or all absent.
- Method-name queries parse greedily against the entity's components, with the operators in the
  data guide; return types are the entity or a projection record (its components by name and
  type), as `List`, `Optional` or `Page`. Unknown names suggest the closest component.
- `@Query` with a leading `select`, `with`, `insert`, `update` or `delete` is full SQL; anything
  else is a condition on the entity's table. `:name` parameters are bound by name; `::` casts and
  quoted text are skipped; unused parameters fail the build. Full selects map to records by
  column label, or to one value.
- Tenancy: `Tenants.fromClaim(claim)` or `Tenants.from(resolver)`; `runAs(tenant, work)` and
  `acrossTenants(reason, work)` (audited as `tenancy.across-tenants`) bind a `ScopedValue`. Every
  generated statement has a filtered form and an `_ACROSS_TENANTS` form chosen per call. Upsert
  adds `where existing.tenant_id = excluded.tenant_id`, so it can't take over another tenant's
  row. A hand-written condition is parenthesized before the filter is added, so an `or` can't
  escape it. Full-SQL `@Query` on a tenant entity must use `:tenant` or say `acrossTenants`.
- `marlin g res` writes a `@Table` record, a `@Repository` interface, a service on
  `insert`/`update` and a matching migration when the app has marlin-data, and imports the
  module that provides `Db` (writing `database/DatabaseModule` when there's none). Hexagonal
  resources keep their in-memory adapter for now: the domain record stays free of `@Table`.
- Tests: processor checks in `RepositoriesTest`; runtime behaviour on Postgres 17 in
  `tests/data` (skipped without Docker).
- Not yet: every check against the schema (phase B): until then a column typo in SQL fails when
  the query first runs, not at build time.

## As built (A2)
- The processor writes `<Entity>_` beside each repository's entity: a `Property<E, T>` per
  comparable component (a `TextProperty<E>` for strings), holding the column, its SQL type, a
  getter method reference and a parser for cursors, plus `PROPERTIES`. Lists, `@Json` and
  `byte[]` get none.
- `CrudRepository.select()` returns a `Select<E>` on a generated `TableModel`: `where`
  (conditions AND together; `Condition.always()` for step-by-step filters), `orderBy` (typed, or
  `Sort` by name with 400 for unknown names), `limit`, `offset`, and `list`, `first`, `count`,
  `exists`, `page`, `slice`, `delete` (refused without a condition). The id is always the last
  order key. Tenant-scoped entities get the same filter as other generated queries, read when the
  query runs.
- Keyset pagination: `slice(size, cursor)` fetches `size + 1` rows after the cursor's row. One
  direction for every key gives a row comparison (`(a, id) < (?, ?)`), served by a composite
  index; mixed directions expand to an `or` of prefixes. The cursor is base64url of a fingerprint
  of the table and order plus each key's value as text (NUL-separated, which Postgres text can't
  contain); a foreign or damaged cursor is a 400. Null key values can't be continued from, and
  say so. Only "next" is supported; going back is the client's history.
- Not built: projections and joins in the builder (phase C), bulk `update` through it.

## As built (A3)
- `benchmarks/data` runs six operations with JMH (one caller, average time) on three stacks
  against one Postgres 17 in Docker: marlin-data's generated repository, hand-written SQL on `Db`,
  and Spring Data JPA 4.2 on Hibernate 7.4 with HikariCP, each written as its documentation
  shows. `run.sh` starts and removes its own labelled container; `--smoke` checks the harness.
- `_Impl` is now generated for every `@Repository`, listed in a module or not, so apps without
  modules can create one, and errors in unlisted repositories are reported. The "not listed"
  warning only appears in builds that have modules.
- The first run showed `Db` costing an extra round trip per call: every pooled connection was
  validated with `isValid` before use, and every statement outside a transaction got its own
  BEGIN/COMMIT. `Db` now trusts a connection used in the last 500 ms (as HikariCP does) and runs
  a single statement outside a transaction in autocommit mode. On the same laptop, find-by-id
  went from about 976 µs to 354 µs.
- Laptop results after that fix (2026-12-18, `benchmarks/data/results/2026-12-18-0522.md`;
  macOS, Postgres in Docker, so absolute numbers include the VM's network): marlin-data was
  within noise of hand-written SQL on every operation except insertOne, where the error bars were
  wide. Against Spring Data JPA, find-by-id took about half the time (354 vs 716 µs) and the
  newest-50 query 494 vs 649 µs; insert of 1,000 took 22 vs 36 ms; two keyset pages took 1.1 vs
  15.1 ms. Spring Data writes keyset conditions as `created_at < ? or (created_at = ? and id < ?)`
  where marlin-data writes the row comparison `(created_at, id) < (?, ?)`; that is the likely
  cause, not yet confirmed with EXPLAIN.
- These are one laptop run. Under the repository's rule, the docs and README make no performance
  claim until a run on documented hardware with nothing else running.

## As built (B1)
- `marlin db sync` starts a labelled, throwaway Postgres container (`postgres:17-alpine` unless
  `--image` says otherwise), applies `src/main/resources/db/migration` in Flyway's order
  (versions compared numerically, then repeatable `R__` files by name; a duplicate version is an
  error), each file in its own transaction, and reads the schema from the catalogs with one SQL
  query (`cli/src/db_snapshot.sql`). It writes `db/schema.json`: Postgres version, each
  migration's SHA-256, enum types, and per table the columns (`format_type` name with domains
  resolved, enum flag, nullability, default, identity, generated), primary key, unique indexes
  and foreign keys. The container is removed however sync ends. On a laptop one sync takes about
  2.5 s, most of it Postgres starting.
- The first sync appends a `// marlin:db-schema` block to `build.gradle.kts` that passes
  `-Amarlin.schema` and `-Amarlin.migrations` to every `JavaCompile` task and declares both as
  inputs, so a new migration reruns compilation. Builds stay offline: the snapshot is committed
  and nothing connects to a database.
- `SchemaCheck` in the processor reads the snapshot (a small JSON reader, no dependency) and
  compares the recorded checksums with the migrations folder; any difference is one error that
  names each file and `marlin db sync`, and no entity is checked against a stale schema. A
  missing file is a warning. Each `@Table` record is then checked for table and columns (with the
  closest name suggested), type fit, primitives on nullable columns, unmapped `NOT NULL` columns
  without a default, the `@Id` as the single-column primary key, a default or identity for
  database-generated ids, `@Version` not null, generated columns and Postgres enum columns.
  Identifiers are folded to lower case, as Postgres does with the unquoted names the generated
  SQL uses.
- Components and modules that depend on a repository that failed these checks are no longer
  reported as missing a provider; the repository's own error is the one shown.
- Unique indexes and foreign keys are recorded but not yet used.

## As built (B2)
- The processor records each `@Query` as the generated code runs it: the SQL with `$n`
  placeholders (the short form as the select it becomes, tenant filter included), and for each
  parameter the type Postgres sees from `Db.bind`. A probe against pgjdbc 42.7 confirmed the
  mapping: `String` and enums as `character varying`, `Instant` as `timestamp with time zone`,
  lists as arrays, and null as no type at all.
- `marlin db sync` compiles the app once with `-Pmarlin.sync=<file>` (the build block turns it
  into `-Amarlin.sync`, which makes the processor write the queries and check nothing), then
  runs `PREPARE` with those types and `EXECUTE ... \gdesc` for the result columns, which
  describes without running. Queries with nullable parameters are prepared a second time with
  those parameters `unknown`, as a null arrives. Errors and hints are stored, not fatal: the
  build reports them at the method. Sync skips compiling when no source mentions `@Query`.
- The build fails for a query missing from the snapshot or changed since (SQL or parameter
  types), SQL Postgres rejects, SQL that fails with a null parameter (with the cast to add), and
  result columns that don't cover the entity, the record's components or the scalar, or don't fit
  their types.
- The build block now applies to `compileJava` only, so test sources aren't held to the
  snapshot, and ends with `// marlin:db-schema:end`; sync replaces the B1 block.
- Writing an optional filter as `(:x is null or col = :x)` has always failed at runtime when
  `x` is null: a null is bound without a type. The check found it; the fix is a cast in the SQL.
- Not checked: result nullability (Postgres doesn't report it for queries), and whether a
  modifying statement touches the rows it should.

## As built (C1)
- A result shape is a record (not a `@Table`) whose first component is the entity it's built
  around. Each later component is a related `@Table` record (one row, null when the key is null),
  a `List` of them (ordered by id, empty when none), or another shape around the related entity.
  Derived `find` methods, short and full `@Query` (selecting the entity's columns) and loader
  methods (one parameter, the entity or a `List` of it) can return shapes; derived names may have
  a word before `By` that only names the result (`findDetailsById`).
- The generated `load<Shape>(List<Entity>)` reads each component with one
  `where key = any(?)` query on the distinct keys and matches rows in memory, so a shape costs one
  query per component at each level, however many rows are loaded. No joins, so nothing is
  multiplied or duplicated. A related tenant-scoped entity keeps its filter, and the repository
  then takes `Tenants` even when its own entity isn't tenant-scoped.
- Relations come from the snapshot's single-column foreign keys on the ids: for one row, a key on
  the entity's table or a unique key on the related table; for a list, a key on the related
  table. None, or more than one, fails the build naming `@Via("column")`, which also works with no
  snapshot. The entity holding the key must map it, with the same type as the id it references.
  With `@Via` and no snapshot, a one-row relation keyed on the related table is checked when
  loading instead: two rows with the same key throw, naming the column.
- A shape that holds itself fails the build. A `marlin db sync` build without a snapshot writes a
  loader that throws, because that build only collects queries.
- Each entity is checked against the schema once, however many repositories and shapes use it.
- Not built: projections and joins in `select()` (the loader methods cover shapes there), many-to-
  many through a join table without an entity for it, and counts inside a shape.

## As built (D)
- `marlin g migration <name>` drafts SQL when the project has `db/schema.json`: it compiles once
  with `-Pmarlin.draft=<file>` (the build block passes it as `-Amarlin.draft`), and `SchemaCheck`
  writes SQL instead of failing for every difference a migration fixes: missing tables and
  columns, types that don't fit, Postgres enum columns, primitives on nullable columns,
  database-generated ids without a default, and unmapped `NOT NULL` columns. Other problems still
  fail the draft build. `@Query` checks are skipped while drafting, and so are relations the
  snapshot lacks; when a shape's relation has no key and the conventional column is mapped
  (`customer_id` on the entity, `order_id` on a list's rows), the draft adds the foreign key,
  with an index for lists.
- The draft comes from the same checks as the build errors, so it fixes exactly what the build
  reports and nothing it doesn't. Columns are `NOT NULL` unless the component carries an
  annotation named `Nullable`. A `NOT NULL` column added to an existing table gets a value for
  existing rows where one is natural, or a comment saying the statement fails on a table with
  rows. Nothing is dropped.
- No difference, `--empty`, or no snapshot writes the empty template as before. The command never
  touches a database; `marlin db sync` then applies the draft to a throwaway one.
- Only entities that repositories store or their shapes load are compared, as only they are checked.

## As built (E1: query budgets)
- Core has `QueryLog`: `HttpPipeline` binds one per request in a `ScopedValue` next to the request
  scope, `RequestScope.carry` carries it into `async` work, and `Db` records every statement (SQL
  with placeholders, time, rows or -1 when it failed). It keeps the first 200 statements and
  counts all of them. `QueryLog.capture(work)` counts any block, also in the surrounding log.
- `@QueryBudget(n)` (marlin-annotations) on a route or controller becomes the route's outermost
  interceptor, so it counts what other interceptors run. Over the budget,
  `marlin.query-budget.on-exceeded` decides: `fail` (500 with the reason; the default in `test`),
  `warn` (a log warning each time; the default in `dev`), `log` (at most once a minute per route;
  the default elsewhere). The message names a statement that ran three or more times, since two
  relations to one table legitimately run the same SQL twice.
- The decision said "a metric in production". Marlin has no metrics yet, so production logs;
  the budget becomes a metric when metrics exist.
- `marlin-metadata.json` routes gain `queryBudget`, shown by `marlin routes`. The OpenAPI document
  is unchanged: a budget isn't part of the API's contract.
- Shapes now have a runtime count in `tests/data`: one book with author, editor and chapters is 4
  statements, and so are all three books.
- `MarlinApp.onRequestCompleted` lets features see each finished request with its `QueryLog`; the
  Dev UI's timeline uses it.

## As built (E2: Dev UI query timeline)
- `QueryLog.Statement` gains `start`, nanoseconds after its log began, so the Dev UI can draw a
  timeline. A `capture` log counts from its own start; the request's log from the request's.
- `CompletedRequest` gains the matched route's path and whether it is internal, so the Dev UI
  skips its own requests and shows `/orders/{id}` next to `/orders/42`.
- `marlin-dev` keeps the last 50 non-internal requests in memory and serves them at
  `GET /_marlin/api/queries`. The Dev UI's **Queries** section lists them; each opens (native
  `<details>`, so the keyboard and screen readers work without script) to its statements with a
  bar, time, rows and SQL. Loops use the same rule as `@QueryBudget`: three or more runs of one
  statement. Status, failures and repeats are spelled out in text, not only in color.
- SQL values are never recorded, so the page shows nothing a log line wouldn't.

## As built (E3: soft delete and audit columns)
- `@DeletedAt` (an `Instant` or `OffsetDateTime`) adds `deleted_at is null` to the shared
  `where` of every generated statement, so reads, counts, exists, `update`, methods by name,
  condition-only `@Query` and shape relations all skip deleted rows. `deleteById`, derived deletes
  and `Select.delete()` become `update ... set deleted_at = now()` on live rows. `TableModel`
  carries the column for `Select`, which also has `withDeleted()`.
- `SoftDeleteRepository<T, ID>` extends `CrudRepository` with `restoreById` and `purgeById`; the
  build fails when its entity has no `@DeletedAt`. `upsert` writes `deleted_at` from the record,
  so upserting a deleted id revives it; `update` never touches it.
- A full-SQL `@Query` that starts with `select` or `with` must mention the column. That is the
  tenant rule's counterpart, and mentioning it is also how a query reads deleted rows, so no
  extra flag is needed.
- `@CreatedBy`/`@UpdatedBy` (`String`, `UUID`, `Long`) take the current request principal's
  subject through `Repositories.actor`; the principal wins over the record so request bodies
  can't forge authors, and outside a request the record's value is kept. Deletes don't touch
  `@UpdatedBy`, so `Select.delete()` and `deleteById` stay one statement with no parameters
  beyond the condition.
- One component has one role: two of `@Id`, `@Version`, `@CreatedAt`, `@UpdatedAt`, `@TenantId`,
  `@CreatedBy`, `@UpdatedBy` and `@DeletedAt` on one component fails the build.
- Schema checks: a NOT NULL `@DeletedAt` column fails the build; drafts write `drop not null`.
  Drafts add the three columns as nullable.
- Unique constraints still see deleted rows; the guide points to partial unique indexes.

