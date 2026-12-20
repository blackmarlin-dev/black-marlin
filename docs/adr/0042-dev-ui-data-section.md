# 0042. A Data section in the Dev UI: entities, repositories and a SQL console

**Status:** accepted; built · **Date:** 2026-12-20 · **Builds on:** [0014](0014-compile-time-data-layer.md), [0041](0041-indexes-unique-and-many-to-many.md)

## Context
To see how the app maps to its database, or to look at the data, people open a separate client
(psql, DBeaver, TablePlus, DataGrip) and give it the same URL, user and password the app already
has. A client doesn't know the app. It can't show which record a table maps to or what SQL a
repository method runs. It can't rerun the SQL a request just ran, and it can't run a query as one
tenant. The Dev UI (`/_marlin`) already shows the SQL each recent request ran and how long it
took, but nothing about the entities, and it can't run anything.

Other frameworks show their mapping in their dev consoles. Quarkus's Dev UI, for example, lists
Hibernate ORM's entity classes and their tables. In Marlin, the processor knows more at build
time: every `@Table` record's columns and their SQL types, ids, versions, relations, indexes and
markers (tenant, soft delete, audit, encrypted), and the exact SQL each generated repository
method runs. Today none of that reaches the running app.

Today the Dev UI is switched by `marlin.dev.enabled`. It's on by default only in the `dev` profile,
and setting it to `false` turns it off there too. Feature modules add their own Dev UI sections
behind the same switch (Kafka events, queues, caches). Swagger works the same way:
`marlin.openapi.enabled` and `marlin.openapi.ui` are on by default in `dev` and off elsewhere.

## Decision
marlin-data adds a **Data** section to the Dev UI, the same way marlin-kafka adds its events. It's
installed only when the app has marlin-data and the Dev UI is on. It has three tabs: Entities,
Repositories and Console.

### Entities and Repositories (no database access)
The processor writes `META-INF/marlin/marlin-data.json` next to `marlin-metadata.json`. In dev,
marlin-data reads it from the classpath, the way `ClientContract` reads the metadata; it doesn't
scan anything. It's a separate file because `marlin-metadata.json` is the CLI's contract, and
this data is only for the Dev UI.

- **Entities:** one row per `@Table` record, with its table, module and repository.
  - Opening one shows:
    - each component with its Java type, column and SQL type, nullability, and default;
    - the id and how it's generated, and `@Version`;
    - the markers: `@TenantId`, `@DeletedAt`, the audit columns, `@Encrypt` (searchable or not), `@Mask`, `@Stored` enums;
    - relations: foreign keys, `@Via` join tables, and the result shapes that load them;
    - indexes and unique values, declared or found in the snapshot, with any undeclared ones marked.
  - The header shows whether `db/schema.json` matches the entities, and when `marlin db sync`
    last wrote it.
- **Repositories:** each repository's methods with the SQL they run, for derived methods,
  `@Query` methods and result-shape loaders. The SQL is shown as generated, since the processor
  wrote it. Queries built at run time with `select()` aren't listed; they show up in the query
  timeline. Each method names its source file and line.

This part reads only build output, opens no connection and runs no SQL. It uses the Data
section's switch, `marlin.dev.data.enabled` (default: on when the Dev UI is on).

### Console (runs SQL)
A console that runs SQL is more dangerous than any other Dev UI section. If it's reachable, it can
read or change every row. So it has its own switch and limits that hold even if someone switches
it on by mistake, like Swagger's `marlin.openapi.ui`:

```yaml
marlin:
  dev:
    enabled: true        # the Dev UI (default: on in the dev profile)
    data:
      enabled: true      # Entities and Repositories (default: on when the Dev UI is on)
    console:
      enabled: true      # the SQL console (default: on when the Dev UI is on)
      writes: false      # insert, update, delete and DDL (default: off)
      timeout: 5s        # statement_timeout for each query
      max-rows: 500      # rows returned; the rest are counted, not sent
```

- `marlin.dev.console.enabled: false` removes the Console tab and its routes. The rest of the
  Dev UI stays on.
- The console only runs in the `dev` profile. If it's switched on in another profile, the app
  refuses to start: "marlin.dev.console.enabled is on in the prod profile. The SQL console only
  runs in dev; remove the key or set it to false."
- It only answers requests from loopback (`127.0.0.1`, `::1`). Any other address gets a 404, so a
  dev app bound to `0.0.0.0` on a shared network doesn't expose it. Running queries needs the
  `X-Marlin-Dev` header, like the other Dev UI actions.

**Limits, so the app stays usable.**
- The console uses one connection of its own, opened when the first query runs and closed after a
  few minutes idle. The app's pool is untouched, so a slow console query can't starve requests.
- Each query runs with `statement_timeout` set to `timeout`. A **Cancel** button calls
  `Statement.cancel()`.
- At most `max-rows` rows are returned. The UI says how many more there were.
- Queries run in a read-only transaction (`set transaction read only`) unless `writes` is on.
  With writes on, a statement that changes data asks for confirmation in the UI. It runs in a
  transaction that the console commits or rolls back on request; DDL commits on its own.

**What it adds over an external client.**
- **From Entities.** Each entity has **Browse**, which runs
  `select * from <table> order by <id> limit 50`. The results are shown under the record's
  component names, with encrypted columns marked rather than shown as bytes.
- **From the query timeline and Repositories.** Each statement gets **Run** and **Explain**.
  They open it in the console with the parameters the request used, or with a form for a
  repository method's parameters. Explain runs `explain (analyze, buffers)` inside a transaction
  that's rolled back, so explaining an update changes nothing.
- **As a tenant.** With `@TenantId` in use, a tenant picker adds the same tenant condition the
  repositories add.
- **History.** The last 50 queries are kept in the browser (localStorage), never on the server.

**Performance.** Outside `dev` none of this is installed, so it costs nothing in production.
`marlin-data.json` is a small resource file in the jar, read only when the Data section is open.
In `dev`, the console costs one idle connection after the first query, plus whatever the queries
you run cost.

## Consequences
- Most look-at-the-data work during development no longer needs a separate client or a second copy
  of the credentials. The mapping the processor checks at build time becomes visible.
- The processor writes one more resource. It changes when entities or repositories change, which
  rebuilds them anyway.
- The console is a dev tool, not an admin panel. Production data stays in the tools and processes
  that are built for it.
- Before the console is built, the Dev UI's Javadoc is corrected. It says `marlin build` leaves
  marlin-dev out, but the module is only `runtimeOnly`. `marlin doctor` warns when marlin-dev is
  on a production image's classpath.

## Not doing
Import and export, schema editing in a form, saved queries shared with a team, ER diagrams, or more
than the app's own database. Full clients do these well, and the Data section doesn't try to
replace them.

## Phases
- **E1:** `marlin-data.json`; the Entities and Repositories tabs; the schema status in the header.
  It needs no connection.
- **Q1:** the read-only console, its switches and the loopback check, plus Browse, and Run and
  Explain from the query timeline and Repositories. Also the Javadoc fix and the `marlin doctor`
  warning.
- **Q2:** `writes`, with confirmation; the tenant picker.

## As built (E1)

- The processor's `DataCatalog` writes `marlin-data.json` at the end of the build, from what the
  repository generator already checked. Entities that only a result shape reads, with no
  repository of their own, are listed too. Each repository method lists the statements it runs, in
  order: its own select first, then each result-shape loader.
- `DataFeature` in marlin-data serves `GET /_marlin/api/data`, merging the files of every jar on the
  classpath. The section's markup and script live in marlin-dev (`DevUiData`), like the other
  sections, and stay hidden when the route answers 404.
- Methods show their signature, not their source file and line. The processor only sees line
  numbers through javac's internal tree API, which framework code doesn't use.
- `db/schema.json` doesn't record when it was written. The header names the Postgres version and the
  migrations it was synced from, the latest last.
- `marlin new` (through `marlin add dev-ui` and `openapi`) writes the `marlin.dev` and
  `marlin.openapi` switches into `application-dev.yml`, with a comment on each, so they can be found
  and turned off. `marlin remove` takes them out again.

## As built (Q1)

- `DataConsole` in marlin-data serves `POST /_marlin/api/data/query` and `/cancel`. Both need the
  `X-Marlin-Dev` header and answer 404 to anyone but loopback, including a loopback proxy that
  forwards a request from elsewhere (`X-Forwarded-For`). `/_marlin/api/data` reports the console's
  settings only to loopback requests, so the tab shows only there.
- `Db.connectAlone()` opens the console's connection with the pool's URL and current credentials,
  outside the pool. Each query runs in `set transaction read only` with `set local
  statement_timeout`, and is rolled back.
- Without parameters a query runs as a plain statement, so a `?` stays SQL (jsonb's `?` operator)
  and a script of several statements returns each result. With parameters, each value is sent
  untyped, so Postgres infers its type from where it's used, as psql does.
- Values come back as psql shows them: Postgres's text for most types, numbers and booleans as
  such, `int8` beyond 2^53 as digits, `bytea` as a short hex prefix, and long text cut at 2,000
  characters.
- **Different from the decision:** Run and Explain from the query timeline don't fill in the values
  the request used. The timeline never records them, since they can hold personal data, so the
  console asks for each `?` instead.
- In Explain, a write in a read-only transaction fails with SQLSTATE 25006. The console then shows
  plain `explain`, the plan without timings, and says the statement wasn't run.
- `marlin new` writes `marlin.dev.console.enabled: true` into `application-dev.yml`.

## As built (Q2)

- With `writes`, a transaction that changed data stays open until `POST /_marlin/api/data/commit`
  or `/rollback`. To decide whether it changed anything, the console asks Postgres
  (`pg_current_xact_id_if_assigned()`) rather than reading the SQL, so `insert ... returning` and
  functions that write count too. Queries in the meantime run inside it. A failure rolls it all
  back, and the answer says so. Left for 2 minutes, it's rolled back, and a later Commit says why
  there's nothing to commit.
- The commit step is the confirmation the decision asked for: the change is visible to the
  console before it's saved, which a dialog before running couldn't show.
- Explain runs inside `savepoint marlin_explain` and rolls back to it, so `explain analyze` of a
  write changes nothing, whether or not a transaction is open.
- The tenant picker fills in parameters rather than rewriting SQL. Browse adds
  `where <tenant column> = ?`. A tenant-scoped repository's filtered statements take the tenant
  last, as the generated code passes it, so it fills in their last `?`. Statements in the query
  timeline aren't changed, since which `?` is the tenant isn't recorded there.
- `marlin new` writes `marlin.dev.console.writes: false` next to `enabled`.
