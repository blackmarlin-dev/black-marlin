# 0048. One database of each kind: Postgres, MySQL or Oracle, beside MongoDB

**Status:** proposed · **Date:** 2026-12-21 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0041](0041-indexes-unique-and-many-to-many.md), [0047](0047-mongodb-in-marlin-mongo.md)

## Context
marlin-data supports Postgres only ([0014](0014-compile-time-data-layer.md)), and the roadmap
lists MySQL behind the same API. marlin-mongo ([0047](0047-mongodb-in-marlin-mongo.md)) adds
MongoDB. Companies also run Oracle, and ask whether one app can use several databases at once.

An app can already use stores of different kinds together (Postgres, Redis, Kafka, queues, file
storage), because each has its own type. Two databases of the same kind would need named
databases throughout: repositories, transactions, schema snapshots, migrations, tests and the
Dev UI. Supporting more relational databases needs a different change: the SQL marlin-data
generates, the schema snapshot and the build-time query checks are all written for Postgres
today.

## Decision

### One of each kind
- An app has at most **one relational database** (Postgres, MySQL or Oracle), **one MongoDB**,
  and one of each other store (Redis, Kafka and so on). They can all be used together.
- The wiring already enforces it: the container holds one `Db` and one MongoDB client. The CLI
  says it earlier: `marlin add mysql` in an app with Postgres refuses and names
  `marlin remove postgres` first.
- Several relational databases in one app, and read replicas, are deferred (see "Later").

### The relational database is chosen per app
- `marlin new --db postgres|mysql|oracle` (Postgres by default), or `marlin add mysql` /
  `marlin add oracle`. The choice adds the JDBC driver, the Flyway database support, the
  `db.*` config, and the database's container in `compose.yaml` and `k8s/`.
- **The API doesn't change.** `@Table` records, repositories, `@Query`, `Db`, `@Transactional`,
  `@Index`/`@Unique`, `@Via`, tenancy, soft delete and audit columns read the same on all three.
- **The generated SQL follows the database:** paging (`limit/offset` or `offset ... fetch next`),
  generated ids (`returning`, generated keys, `returning into`), several-row inserts, upserts,
  identifier case (Oracle folds unquoted names to upper case), booleans, and the codes that mean
  a duplicate in a unique index, so a duplicate still answers 409 naming the field.
- **Postgres-only features fail the build elsewhere,** naming what to use instead: Postgres enum
  types, arrays, `jsonb` operators, partial indexes and GIN/GiST/BRIN indexes, and `ilike`.

### Checks per database
- `marlin db sync` starts the app's database in a throwaway container (`postgres:17-alpine`,
  `mysql:8.4`, `gvenzl/oracle-free:23-slim`, or `--image`), applies the migrations and reads the
  schema from that database's catalogs into `db/schema.json`, which records which database it is.
  The processor checks `@Table` records against it as now.
- `@Query` checks use what each database can describe without running a statement. Postgres
  describes parameters and result columns; Oracle and MySQL describe result columns through
  their drivers, and MySQL reports parameter types less precisely. The build says which checks
  ran, and the guide lists what each database checks.

### Modules built on Postgres
- The database stores in marlin-queue, marlin-kafka's outbox, marlin-scheduler's job lock,
  marlin-accounts and marlin-oauth2, and the Dev UI SQL console, use Postgres SQL today. Each is
  ported to MySQL and Oracle in turn. Until one is, an app on that database refuses to start
  with that store, naming the module and the alternative (often the Redis store).

### Supported versions
- Postgres 15 and later (CI on 17), MySQL 8.4 LTS and later, Oracle Database 23ai and later
  (CI on Oracle Database Free). Oracle 19c only if users ask for it: CI can't run it freely.
- Drivers are added to the app, never bundled in Marlin: MySQL Connector/J is GPL with the
  Universal FOSS Exception and Oracle's ojdbc is under Oracle's Free Use Terms. The guide names
  the licenses; MariaDB Connector/J (LGPL) works for MySQL too.

## Phases
1. **R1:** the database seam in the processor and runtime (dialect chosen from `db/schema.json`
   and `db.url`), MySQL: generated SQL, snapshot, checks, Flyway, Testcontainers, `marlin new`
   and `add`.
2. **R2:** Oracle, the same way.
3. **R3:** the queue store, outbox, job lock, accounts and OAuth2 stores, and the Dev UI console
   on MySQL and Oracle.

## Not doing
- SQL Server, MariaDB-specific features or SQLite in this ADR.
- Several relational databases or several MongoDB databases in one app (for now).
- Hiding the differences: a feature one database lacks fails the build rather than being
  emulated slowly.

## Later
- **Several relational databases and read replicas.** If apps need them, the design considered
  on 2026-12-21 is: each extra database a small class (`@Database("reports") final class
  ReportsDb extends Db`), `@Repository(database = ReportsDb.class)` and
  `@Transactional(ReportsDb.class)`, a snapshot and migrations per database under
  `db/reports/`, and no transaction across databases; replicas listed under `db.replicas`, used
  for reads marked `@Replica`, with writes and transactions always on the primary. It would be
  its own ADR.

## Consequences
- Teams on MySQL or Oracle can adopt Marlin without changing databases, and keep the generated
  repositories and build-time checks.
- One relational database per app keeps transactions, migrations and the Dev UI simple, and
  covers most services; apps that need two databases wait for the later ADR or use two services.
- Every SQL feature now has three databases to generate, check and test, so CI runs the data
  tests on all three.
