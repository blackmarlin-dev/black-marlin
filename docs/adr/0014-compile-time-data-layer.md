# 0014. A data layer generated at build time and checked against the schema

**Status:** accepted, not built yet · **Date:** 2026-12-17 · Narrows the vision's "no ORM" non-goal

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
