# 0014. A data layer generated at build time and checked against the schema

**Status:** accepted; phase A1 and A2 built · **Date:** 2026-12-17 · Narrows the vision's "no ORM" non-goal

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
- Not yet: the benchmark harness against Spring Data JPA and hand-written JDBC (A3), and every
  check against the schema (phase B): until then a column typo in SQL fails when the query first
  runs, not at build time.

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
