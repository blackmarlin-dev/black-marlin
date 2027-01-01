---
title: Dev mode, Swagger and the Dev UI
---

# Dev mode, Swagger and the Dev UI

`marlin dev` builds the app, runs it with the `dev` profile and restarts it when a file under
`src/` changes. While it runs, single keys control it:

| Key | Does |
| --- | --- |
| `r` | Rebuild and restart now, such as after changing a `.env` file |
| `o` | Open the Dev UI (`marlin add dev-ui` adds it) |
| `d` | Open the API docs, Swagger UI (`marlin add openapi`) |
| `c` | Clear the screen |
| `h` | Show the keys |
| `q` or Ctrl+C | Stop the app gracefully and quit; during a build, cancel it |

The keys print under the app's banner once it's ready, listing `o` and `d` only when the app has
the Dev UI and the API docs:

```text
  ◆ Black Marlin 0.1.0  ·  depot  ·  ready in 588 ms

    listening  http://127.0.0.1:6275
    docs       http://127.0.0.1:6275/docs
    dev ui     http://127.0.0.1:6275/_marlin
    profile    dev
    routes     1 route · modules style · helidon engine on virtual threads

  Press a key
    r  rebuild and restart
    o  open the Dev UI
    d  open the API docs (Swagger UI)
    c  clear the screen
    h  show these keys
    q  stop and quit (Ctrl+C does the same)
```

After a restart they fit on one line under the new banner:
`r restart · o Dev UI · d docs · c clear · h keys · q quit`. To find the banner, `marlin dev`
reads the app's output and passes it on, so it tells the app whether to use colour: `FORCE_COLOR`
in a terminal with colour, `NO_COLOR` otherwise (`marlin.log.color` in the app still wins).

`o` and `d` open `localhost` on the port the `dev` profile resolves to, with `.env` and
environment variables applied as `marlin config dev` shows them. Keys work in a terminal; when
`marlin dev` runs without one (an IDE task, CI), it just watches files. On Windows, type the key
and press Enter. If the app stops on its own, `marlin dev` says so and starts it again on the next
save or `r`.

In the `dev` profile:

| URL | What |
| --- | --- |
| `/docs` | Swagger UI, bundled (no CDN), generated from compile-time route metadata |
| `/openapi.json` | The OpenAPI 3.1 spec |
| `/asyncapi.json` | The AsyncAPI 3 document, when the app has [Kafka events](../microservices/kafka.md#seeing-it) |
| `/_marlin` | Dev UI: totals, the SQL recent requests ran, your entities and repositories, logs, caches, queues, [Kafka events](../microservices/kafka.md#seeing-it), health, modules, routes, effective config with sources |
| `/health`, `/health/live`, `/health/ready` | Always on; see [health](health-and-shutdown.md) |

The Dev UI shows one section at a time, picked from the sidebar, and the address names it
(`/_marlin#logs`), so a section can be bookmarked and the browser's back button returns to the last
one. Sections for features the app doesn't use aren't listed.

Error responses include the exception detail in `dev` and `test`, never in other profiles.

Outside `dev`, enable OpenAPI explicitly:

```yaml
marlin:
  openapi:
    enabled: true   # /openapi.json
    ui: true        # /docs
```

## The query timeline

The Dev UI's **Queries** section lists the last 50 requests, newest first, with their status,
time and how many SQL statements they ran. Open one to see each statement in order: a bar for
when it started and how long it took, the rows it read or changed, and the SQL with `?`
placeholders (values are never shown). A statement that ran three or more times in one request is
marked as a likely loop, the pattern [`@QueryBudget`](../data/queries.md#query-budgets) catches in tests:

```text
GET /books/authors-in-a-loop · likely a loop          200   11.9 ms   16 statements
  These statements ran again and again. A query per row is usually a loop: load the rows
  together, with a result shape or = any(?).
  • 5 times: select id, name from authors where id = any(?) order by id
```

Requests to Black Marlin's own routes (`/_marlin`, `/docs`, `/health`) aren't listed. Press
**Refresh**, or switch back to the tab, to load newer requests. The list lives in memory and
starts empty when the app restarts. `GET /_marlin/api/queries` returns the same data as JSON.

Calls to other services made with [marlin-client](../techniques/http-client.md) show under **Calls to other
services** in the same request, on the same time scale as its SQL. Each call shows its method, the
URL without the query string (which can hold keys), the time it took (retries included) and the
status, or "no answer" when the service never answered.

Apps with [scheduled jobs](../techniques/scheduler.md) get a **Jobs** section: each job's schedules, its next
run, its last run (time, statements and error) and a **Run now** button.

Apps with [queues](../techniques/queues.md) get a **Queues** section: counts per state for each queue, the jobs
behind each count with their payload and error, and **Retry** and **Remove** for failed jobs.

Apps with [locks](../techniques/locks.md) get a **Locks** section. It lists each `@Leader` method: whether this
instance leads it, waits or has it turned off; which instance holds its lock, with the token and
the lease left; how often it has led here; and its last error. Below that are the locks this
instance holds now, from `tryRun`, `acquire`, leaders and scheduled runs. The section refreshes
every few seconds while it's open.

Apps with [devices](../security/devices-and-networks.md#devices) get a **Devices** section: the latest devices of every
account, with what each client declared, whether it's signed in, trusted (and until when) or
signed out, whether `DeviceContext.isNew()` is true, and when it was first and last seen. Its
note shows the new-device rule, how new devices are told about, and the trust, new and retention
times. Apps with [network](../security/devices-and-networks.md#networks) get a **Networks** section: the latest
sightings, each with its address, ISP and ASN, place, Tor, VPN, proxy and hosting flags, account
and device, and how often it was seen. Its note says which IP files are loaded and how old they
are, whether the Tor list has been downloaded, and whether a `NetworkIntelligence` is provided.
Both are read-only, and neither shows a device's key or its hash.

Apps with [webhooks](../techniques/webhooks.md) get a **Webhooks** section: each endpoint with its events, and
whether it's on or was turned off (and why), with its failures in a row; then the latest
deliveries, each with its event, state, the endpoint's answer, attempts, error and when it was
last tried. Its note shows the attempts, backoff, timeout, when an endpoint is turned off and how
long deliveries are kept. Secrets are never shown. Apps with [feature flags](../techniques/feature-flags.md) get
a **Flags** section: every flag, who it's on for, and whether it's set in configuration or the
database. Database flags have a button that turns them on or off for everyone; configuration
flags change only in `application.yml`.

Apps with [in-process events](../techniques/events.md#seeing-events) get an **App events**
section: each event type with its `@OnEvent` listeners, when each runs and how often it failed,
and how often the event was emitted; then what async and after-commit listeners threw, and the
last 50 emits with their values. It refreshes every few seconds while it's open.

Apps with [WebSockets](../techniques/websockets.md#in-development) get a **WebSockets** section:
each socket with who may connect, the messages it takes and sends and its presence statuses; the
connections open on this instance with their rooms and message counts; each room with its
[presence](../techniques/presence.md) members; and the last 100 messages either way.

## Entities and repositories

Apps with [marlin-data](../data/entities.md) get a **Data** section. Everything in it comes from what the
processor read when the app was built, so it opens no connection and runs no SQL. Rebuild to see
changes.

- **Entities** lists each `@Table` record, including ones only a result shape reads. Each entity shows:
  - its table, repository and module;
  - each component with its column, Java type, SQL type, whether it's nullable, its default and its markers (`@Id`, `@Version`, `@TenantId`, `@Encrypt`, `@Mask`, ...);
  - the foreign keys to and from its table;
  - its indexes. Ones that exist in the database but aren't declared with `@Index` or `@Unique` are marked **Not declared**.
- **Repositories** lists each repository's methods: the signature, how the SQL was written (`@Query`,
  from the method's name, or a loader for a [result shape](../data/relations.md)), and the SQL each
  one runs, in order. A method that returns a result shape shows the query for each relation too.
  CrudRepository's own statements (`findById`, `insert`, ...) are folded away at the end.

SQL types, foreign keys and indexes come from `db/schema.json`. If the build had none, the section
says so. Run [`marlin db sync`](../data/schema-checks.md) to fill them in.
Each entity and repository has its own address, such as `/_marlin#data/entities/Order`, and
`GET /_marlin/api/data` returns the same data as JSON.

## The SQL workspace

Apps with marlin-data get an **SQL** section: the database's tables beside an editor, as in a
database client, so most look-at-the-data work needs no separate client and no second copy of the
credentials. A bar across the top says which database you're connected to, as which user, on which
host and Postgres version, and whether writes are on.

- **Tables.** The list on the left shows every schema, table, view and materialized view, with an
  estimate of its rows. Tables an entity reads are marked. Open a table to see its columns, key and
  foreign keys, or click it to open it in a tab.
- **Table tabs.** A table opens a page of rows at a time, ordered by its primary key. Click a column
  header to sort by it. Type in the row under the headers to filter a column: text matches anywhere
  in the value, `=` matches exactly, `>`, `<`, `>=` and `<=` compare, `^` matches the start, and
  `null` or `!null` check for nulls. Postgres does the sorting and filtering, with your values sent
  as parameters. **Structure** lists the columns, indexes and foreign keys, and **Open as SQL**
  puts the page's statement in a query tab.
- **Query tabs.** Write SQL with line numbers and highlighting. **Run** (Ctrl+Enter, or ⌘+Enter on
  a Mac) runs the statement at the caret, or the selection; **Run all** (add Alt) runs every
  statement; **Explain** (add Shift) runs `explain (analyze, buffers)`, so the plan shows real
  timings. A statement that changes data isn't run while writes are off: you get its plan without
  timings. A `?` in the statement gets a field above the editor (an empty field is null). Tabs and
  the last 50 queries (under **History**) are kept in your browser, never on the server. Esc stops a
  running query; in the editor, Tab indents, so press Esc first to Tab out of it.
- **Completion.** As you type, the editor offers what fits at the caret: after `from` or `join`,
  tables and views; after `o.`, the columns of the table aliased `o` in that statement; elsewhere,
  columns of the statement's tables, then tables, schemas and keywords. Ctrl+Space asks for it,
  the arrow keys move, Enter or Tab takes one and Esc closes the list. Names that need quoting come
  quoted.
- **Plans.** **Explain** shows the plan as a tree. Each step shows the time it took on its own,
  without the steps under it, with a bar for its share of the whole, and the rows it returned
  against the rows Postgres expected. The slowest step is marked, and so is any step whose estimate
  was off by 10 times or more, which usually means stale statistics (run `analyze`) or a condition
  Postgres can't estimate. **Text** shows the plan as psql prints it, and **Copy plan** copies that
  text.
- **Results.** Each column shows its name and type, numbers line up on the right and nulls show as
  `NULL`. Click a header to sort, drag its edge to resize it, and use the arrow keys to move between
  cells. Ctrl+C (⌘+C) copies a cell, Enter or a double-click opens it in full (JSON comes indented),
  and **Copy as** copies the rows as CSV, TSV, JSON or insert statements. Several statements get a
  tab each, and notices (`raise notice`) go under **Messages**.
- **Errors** say what Postgres said, with its detail, hint and SQLSTATE, and the editor underlines
  where it went wrong.

**Browse rows** on an entity opens its table. **Open in SQL** on a repository's statement, or on a
statement in the [query timeline](#the-query-timeline), opens its SQL in a new query tab. The
timeline never keeps the values a request sent, since they can hold personal data.

The workspace is built so that switching it on by mistake can't hurt anything:

- **Dev only.** It runs only in the `dev` profile. If `marlin.dev.console.enabled: true` is set in
  another profile, the app doesn't start, and the error tells you to remove the key.
- **Your machine only.** It answers requests from `127.0.0.1` and `::1` only, so a dev app bound to
  `0.0.0.0` on a shared network doesn't expose it. Every request needs the `X-Marlin-Dev` header,
  which the Dev UI sends, so another website can't trigger one.
- **Read-only unless you say so.** Every query runs in a read-only transaction that's rolled back.
  Writes need `marlin.dev.console.writes: true` (below).
- **Away from your requests.** It uses one connection of its own, opened on the first query and
  closed after 5 minutes idle, so your requests never wait for the workspace.
- **Limited.** Each query stops after `timeout` (`statement_timeout`), and at most `max-rows` rows
  come back. Rows past that are counted, up to 10,000, not sent.

```yaml
marlin:
  dev:
    console:
      enabled: true    # on with the Dev UI in dev; false removes the SQL section
      writes: false    # true: insert, update, delete and DDL too, committed when you say
      timeout: 5s
      max-rows: 500
```

### Changing data

With `writes: true`, a statement that changes data (an `insert ... returning` too) runs in a
transaction that stays open. **Uncommitted changes** appears in the top bar, with **Commit** and
**Roll back**. Until you choose, the queries you run and the table tabs see the change and nobody
else does, so you can check it first. If a statement fails, the whole transaction is rolled back, as in psql. Changes left
waiting for 2 minutes are rolled back, so they don't hold locks while you're away. **Explain**
never changes anything: it runs inside a savepoint and rolls back to it. Click **Uncommitted
changes** to see the statements waiting, rows changed in table tabs included, with their values.

Table tabs can change rows too, in the same transaction:

- **Edit a cell.** Double-click it, press Enter, or start typing. Enter saves, Esc cancels and Tab
  saves and moves right; **NULL** sets the cell to null. Long values, JSON and XML open in a larger
  editor, where ⌘+Enter (Ctrl+Enter) saves.
- **Add row** opens a form with a field for each column: give it a value, or leave Postgres its
  default or null. **Duplicate** fills the form from the selected row, leaving out a primary key
  Postgres fills in.
- **Delete** (or the Delete key) deletes the selected row.

Each change picks its row by the whole primary key, `update ... where id = ?`, and is shown in its
table until you commit or roll back. A change that fails is undone on its own: the others still wait
for **Commit**, and the error stays above the rows until you dismiss it. Views, tables without a
primary key, and columns Postgres computes (generated and `generated always` identity columns) can't
be changed here, and the table says why; use a query tab for those.

### Tenants

If an entity has a `@TenantId`, the Data section shows a **Tenant** field. **Browse rows** on that
entity opens its table filtered to that tenant. **Open in SQL** on a repository's statement fills in
its last `?`, the tenant the generated code passes, unless it's one of the `_ACROSS_TENANTS`
statements.

## MongoDB documents

Apps with [marlin-mongo](../data/mongodb.md) get a **Documents** section. Like the Data section, it shows
what the processor read when the app was built. Rebuild to see changes.

- **Documents** lists each `@Document` record. Each one shows:
  - its collection, repository and module;
  - each component with the field it's stored as, its Java type and its markers (`@Id`, `@Version`, `@TenantId`, `@Ref(Customer)`,
    `@Encrypt`, `@Encrypt(searchable, hash in nationalId_idx)`, ...). [Encrypted fields](../data/mongodb.md#encrypted-fields) show in the
    browser as stored, never as plain values;
  - its indexes, with keys, uniqueness, partial filters and TTL;
  - the generated `$jsonSchema` validator.
- **Repositories** lists each repository's methods. Each shows its signature, how it was written
  (from the method's name, `@Query` or `@Aggregate`), and the filter or pipeline it sends, with `?0`
  for the first argument. It also says when the repository adds the current tenant or skips deleted
  documents.

With the document browser on, the section also reads from MongoDB:

- How many documents each collection holds, about.
- Whether each declared index is **Built**. An index that exists in MongoDB but not on the record is
  marked **Not declared**.
- The **Browse** tab: pick a collection, write a filter and a sort in Extended JSON, and choose
  **Find** (or Ctrl+Enter). Each document opens to show its full JSON. **Browse documents** on a
  record opens its collection. **Open in browser** on a repository method fills in its filter,
  where you replace `?0` with a value.

The browser follows the SQL workspace's rules, plus a few of its own:

- **Dev only.** It runs only in the `dev` profile. If `marlin.dev.documents.enabled: true` is set in
  another profile, the app doesn't start.
- **Your machine only,** and finding needs the `X-Marlin-Dev` header, as for the SQL workspace.
- **Read-only.** It only reads, and only collections a `@Document` record declares. It refuses
  `$where`, `$function` and `$accumulator`, which run JavaScript on the server.
- **Limited.** Each read stops after `timeout`, and a page holds at most `max-documents`. Matches
  past the page are counted, up to 10,000.
- **No filters added.** It shows every tenant's documents, deleted ones included. The repositories
  are what filter those.

```yaml
marlin:
  dev:
    documents:
      enabled: true       # on with the Dev UI in dev; false removes the Browse tab
      timeout: 5s
      max-documents: 50   # at most 500
```

Each record and repository has its own address, such as `/_marlin#documents/records/Order`.
`GET /_marlin/api/mongo` returns the catalog as JSON.

## Turning parts off

`marlin new` writes the switches into `application-dev.yml`, so you can turn each part off:

```yaml
marlin:
  openapi:
    enabled: true   # /openapi.json
    ui: true        # Swagger UI at /docs
  dev:
    enabled: true   # the Dev UI at /_marlin
    data:
      enabled: true # its Data section
    console:
      enabled: true # the SQL section
```

`marlin.dev.enabled: false` turns the whole Dev UI off, with the sections other modules add.
`marlin.dev.data.enabled: false` removes the Data and Documents sections,
`marlin.dev.console.enabled: false` only the SQL section, and `marlin.dev.documents.enabled: false`
only the document browser. Outside the `dev` profile, all of these are off unless set to `true`.

## Overview, logs, caches, health and modules

The links under the header jump to each section; sections for modules the app doesn't use are
left out.

**Overview** shows totals since the app started, read from its [metrics](../techniques/ops.md#whats-recorded):
requests, server errors (5xx), mean and 95th-percentile time, heap, CPU, threads and garbage
collection. Below them are the routes, busiest first, the database pools (in use, idle, waiting,
and how long requests waited for a connection) and the calls to other services. It refreshes every
5 seconds. For the last 15 minutes as charts, and in production, use the [ops view](../techniques/ops.md).

**Logs** keeps the last 500 log events, newest first, from SLF4J, `System.Logger` and
`java.util.logging`. It keeps only what your log level lets through. Filter by level or by request
id. Pick a request id in a log line to see only that request's events. In **Queries**, open a
request and choose **Show its logs**. Each line shows its key-value pairs, and errors have their
stack trace (long traces are cut at 8,000 characters). **Clear** empties the list; it doesn't
touch the console. This needs [marlin-logging](../techniques/logging.md).

**Caches** lists each [`@Cached`](../data/caching.md) cache: where it's kept, how long, hits, misses, hit
rate, calls that bypassed it inside a transaction, and evictions. **Clear** empties one cache on
every instance, as `caches.clear(name)` does.

**Health** runs the checks `/health/ready` runs and shows each one's status, time and details.
**Modules** lists the modules the processor recorded, with what each imports, provides, exposes as
controllers and exports.

The same data is JSON at `/_marlin/api/overview`, `/logs?level=warn&request=…`, `/caches`,
`/health` and `/modules`. Actions (`POST /_marlin/api/logs/clear`,
`/_marlin/api/caches/clear?name=…`) need the `X-Marlin-Dev` header, which the Dev UI sends, so
another site can't trigger them. None of these routes, and no log buffer, exist outside dev mode.

`marlin-dev` should be `runtimeOnly` and is meant for development; leave it out of production
images.

## Not in dev mode yet

A restart rebuilds and starts the JVM again; there's no reloading of changed classes in place.
`marlin dev` doesn't start a database for you: `docker compose up -d postgres` starts the one
in the `compose.yaml` that `marlin add docker` writes ([Docker](../deployment/docker.md)). It
doesn't rerun tests on save either; run `marlin test`.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| DevTools restart | `nest start --watch` | `marlin dev` |
| springdoc's `/swagger-ui.html` | `@nestjs/swagger`'s `SwaggerModule` | `/docs`, from `marlin add openapi` |
| Actuator endpoints in a browser | — | The Dev UI at `/_marlin` |
| `spring.profiles.active=dev` | `NODE_ENV=development` | The `dev` profile, which `marlin dev` sets |

## Related pages

- [Configuration](../overview/configuration.md): profiles and `.env`
- [Health and shutdown](health-and-shutdown.md): how a restart drains requests
- [OpenAPI](../apis/openapi.md): the spec behind `/docs`
- [Logging](../techniques/logging.md): the logs the Dev UI keeps
