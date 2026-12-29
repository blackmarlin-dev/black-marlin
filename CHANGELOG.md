# Changelog

All notable changes to Black Marlin are recorded here. Versions follow
[semantic versioning](https://semver.org); before 1.0, a minor version can change the API.

## Unreleased

- **Presence on WebSockets (ADR 0096):** `@Presence` on a socket keeps each room's members as
  accounts, across instances, and sends `presence.state`, `presence.joined`, `presence.left` and
  `presence.status` without a handler. A reload within `marlin.sockets.presence.grace` (5s)
  isn't a leave. Clients set their status with a `presence.status` message and the server with
  `session.status(...)`, checked against `@Presence(statuses)`. `sockets.members(room)`,
  `online(subject)`, `status(subject)` and `onOffline(listener)` read it on the server.
- **WebSockets, phase 2 (ADR 0069):** the TypeScript client gets `api.sockets.<name>(args)`,
  typed both ways from `@OnMessage` and the new `@Sends`, reconnecting with a fresh ticket and
  keeping `presence` up to date. Sockets go into `marlin-metadata.json` and `marlin routes`. The
  Dev UI has a WebSockets section with the sockets, connections, rooms and the last 100
  messages. Each message is a new span in the upgrade's trace. `TestSocket.waitFor(type)` skips
  other messages.

- **WebSockets (ADR 0069, phase 1):** `marlin add websockets` adds `marlin-sockets`. A
  `@Socket("/chat")` class has `@OnOpen`, `@OnMessage("say")` and `@OnClose` methods, called by
  generated code, with JSON envelopes read into validated records, or raw frames with `@OnText`
  and `@OnBinary`. Access rules are checked at the upgrade and per message; browsers connect
  with their cookie or a single-use ticket from `POST /_marlin/socket-ticket`, and an `Origin`
  check keeps other sites' pages out. Each connection has a bounded send queue and size, rate,
  ping and idle limits, and is closed with 4401 when its token expires. `Sockets` sends to
  rooms, an account's connections or everyone, across instances with Redis. Tests connect with
  `client.socket(path)`. Sockets run on the Helidon engine.
- **`marlin graph` draws a tree:** each module under the one that imports it, from the root
  module down, with its providers, controllers and exports, in colour at a terminal. At a
  workspace's root it shows every app, and says which haven't been built yet.
- **In-process events in the Dev UI and the CLI (ADR 0089):** the Dev UI's App events section
  shows each event type with its listeners, how often it was emitted, the last 50 emits and what
  async and after-commit listeners threw. `marlin explain <module>` lists what the module listens
  to, and a listener cycle's error names the listeners that go round.
- **Audit entries the app writes (ADR 0092):** `auditLog.record("order.refunded", "orders", id,
  details)` writes an entry of your own to `marlin_audit_log`, with the caller, tenant and
  request filled in and in the current transaction. `AuditContext.because("support ticket
  4411")` gives every later entry in the request a reason, the automatic ones too.
  `marlin.audit.events` keeps Marlin's security events, such as sign-ins and denials, in the
  same table. The table gains `details` and `reason` columns.
- **Auditing in config (ADR 0090):** `marlin.audit.tables` (a list, or `all`), `level` and
  `levels` audit tables per environment beside `@Audited`. Config adds tables and raises levels,
  never lowers them, and is chosen once at startup, so a write costs what it does with
  `@Audited`. `marlin.audit.enabled: false` turns auditing off outside prod only.
- **Record mappers (ADR 0091):** a `@Mapper` interface becomes a generated class with a
  constructor call per method, from an entity to a view, a request to an entity, or a patch onto
  a row. Components match by name; `@Mapping` adds paths, constants, methods and `ignore`, and
  `@Default` fills what nothing else does. Maps, other mappers (`uses`) and nested records
  convert. A component nothing fills, or a type that doesn't convert, fails the build.
  `marlin g mapper order --from Order --to OrderView` writes one for two records.
- **In-process events (ADR 0089):** `marlin add events` adds marlin-events. Modules emit records
  with `AppEvents.emit`, and `@OnEvent` methods in other modules run during the emit, after the
  transaction commits (`when = AFTER_COMMIT`), or on a virtual thread (`async = true`). The
  processor checks and wires the listeners; `appEvents.record()` keeps what was emitted in tests.
- **Gateway tries another instance (ADR 0066):** when an instance refuses the connection, the
  request goes to the next one, up to three, before the gateway answers 502. Nothing was sent,
  so this holds for a POST too.
- **Gateway routes from your apps (ADR 0066):** `marlin g app edge --features gateway
  --routes-to all` (or `marlin add gateway --routes-to orders,catalog`) writes the gateway's
  routes from the other apps' paths, methods and access, as config you can edit. Running it
  again adds new routes and lists changed ones without touching yours. Gateway paths take
  `{id}` and `*` segments, and a gateway refuses postgres, mongo and accounts.
- **marlin-client on the same HTTP/1.1 client (ADR 0018):** `Http` and `@HttpClient` calls to
  `http://` addresses that go direct now run on the calling virtual thread, through the client
  marlin-gateway uses, instead of `java.net.http`'s hand-offs. Redirects, refused headers,
  timeouts, gzip and size limits behave as before. A call that can't be repeated, such as a
  POST, goes only on a connection the service hasn't closed. `https://`, proxies and HTTP/2
  stay on `java.net.http`.
- **The gateway's own HTTP/1.1 client (ADR 0066):** marlin-gateway no longer proxies through the
  JDK `HttpClient`, which handed every request to another thread and back. Its client blocks on
  the caller's virtual thread, sends the path and query exactly as the caller did, pools
  connections per instance (`marlin.gateway.idle-timeout`, 4s, and
  `marlin.gateway.max-idle-connections`, 256), and refuses with a 502 any answer whose framing is
  ambiguous, such as one with both `Content-Length` and `Transfer-Encoding`. A request is sent
  again on a new connection only when it is safe: a GET, HEAD or OPTIONS, or one with an
  `Idempotency-Key`. A route's `timeout` now also bounds each pause in a streamed answer. The
  reader of answers is fuzzed in CI.
- **Comparison suites (ADR 0088):** `benchmarks/gateway/run.sh` now runs Spring
  Cloud Gateway on WebFlux and on Web MVC beside marlin-gateway, one at a time in front of the
  same app, and checks that each answers what the app answers. `benchmarks/frameworks/run.sh
  --suite data` runs a find, a list, an insert and a versioned update through marlin-data, Spring
  Data JPA, Panache and TypeORM. `--suite queries` runs a join and a report through both of
  marlin-data's query builders and TypeORM's QueryBuilder, checked against the same SQL.
  `--suite clients` calls an upstream through marlin-client's `Http` and `@HttpClient`, Spring's
  `RestClient`, HTTP interfaces and `RestTemplate`, Quarkus REST Client, and NestJS's
  `HttpService`, axios and undici.
- **Trace context on every hop (ADR 0076, phase 1):** each request continues a valid W3C
  `traceparent` or starts a trace, and every hop the app makes carries it on: marlin-client
  calls, the gateway, Kafka events (through the outbox too), gRPC calls, queue jobs and
  webhooks. Consumers, workers and gRPC services continue it. `ctx.traceId()`, `ctx.spanId()`
  and `TraceContext.current()` read it; JSON logs carry `trace_id` and `span_id`, text logs
  `trace=` on warnings and 5xx lines, and audit events `traceId`. `marlin.tracing.enabled:
  false` turns it off, and `marlin.tracing.response-header: true` adds `traceresponse`.
  `X-Request-Id` is unchanged. **Changed:** problem+json bodies gain `traceId`. **Upgrade:** an
  app with a queue on Postgres runs `marlin add queue` again to get the
  `marlin_queue_trace` migration; until then jobs run, each in a new trace.
- **Tenants from subdomains (ADR 0077, phase 1):** `Tenants.fromSubdomain("shelf.app")` (and
  `MongoTenants.fromSubdomain`) makes `acme.shelf.app` tenant `acme`. Reserved names and the base
  domain have none, `acme.localhost` works in dev, and `X-Forwarded-Host` counts only from
  trusted proxies. `.orClaim("tenant")` falls back to the token and refuses with 403 a caller
  whose token names another tenant than the host. `.customDomains(lookup)` and `.knownBy(...)`
  are cached, misses included, and unknown tenants answer 404 without saying whether they
  exist. `.allowCrossTenant(role)` is audited. **Changed:** a CORS wildcard such as
  `https://*.example.com` now matches one label only, not `a.b.example.com`.
- **API gateway (ADR 0066, phase 1):** `marlin add gateway` (or `marlin new edge --features
  gateway`) makes an app a gateway. Routes under `marlin.gateway.routes` match a path and
  methods and go to a URL or a service name, with `strip-prefix`, a timeout, and an access rule
  that every route must have. Bodies stream both ways. Hop-by-hop headers are dropped,
  `X-Forwarded-*` and the request id are set, and every `Set-Cookie` comes back. An unreachable
  service is a 502 that doesn't tell the caller where it runs. `GatewayFilter` providers run
  Java before the request goes on. `Context` gains `headers(name)`, `headerNames()`,
  `rawPath()`, `rawQuery()` and `setCookieHeader(...)`. `benchmarks/gateway` measures the
  gateway against calling the app directly.
- **OAuth claims and `marlin identity check` (ADR 0065, phase 1):** `auth.roles-claim` and
  `auth.permissions-claim` (and `rolesClaim(...)`, `permissionsClaim(...)`) take several claims
  and dotted paths, so Keycloak's `realm_access.roles` and `resource_access.<client>.roles`
  work without code, and `permissions-claim: scope` turns OAuth scopes into permissions.
  `marlin identity check` reads a workspace's apps together and fails when a caller asks for a
  scope its target never checks or an audience it doesn't accept, or when two apps accept one
  audience.
- **Audit logs on data (ADR 0061, phase 1):** `marlin add audit` adds marlin-audit and the
  `marlin_audit_log` table. `@Audited` on a `@Table` record, or on a `package-info.java` for
  every table under it, records each change in the same statement as the change: who, when, the
  tenant, the request id, the row and the action. `level = ADVANCED` adds the values before and
  after; `@Encrypt` and `@NotAudited` columns are recorded as "changed". Repository writes,
  derived deletes, `@Query` writes to the table and the query builder's writes are all
  recorded. `AuditLog` reads a row's history, a caller's changes, a time range or a request.
  New page: Data → Audit logs.
- **Money in tables and documents (ADR 0083, phase 3):** an `@InCurrency("NGN") Money`
  component is a `numeric` column (a `Decimal128` in MongoDB), checked against the currency's
  decimals, and a `Currency` component is its code. Finders take Money and refuse another
  currency. A `double` named like money (`price`, `amount`, `total`...) in an entity or request
  body gets a warning. `marlin.json.big-decimal-as-string: true` writes plain `BigDecimal` as
  strings, with OpenAPI and the TypeScript client following. Field lists gain `money(NGN)` and
  `currency`.
- **`@Column` rules (ADR 0083, phase 2):** `@Column` takes JPA's attributes: `name`,
  `nullable`, `unique`, `length`, `precision`, `scale`, `columnDefinition`, `insertable`,
  `updatable` and `comment`. They create nothing: the build checks each against
  `db/schema.json` and names the fix, and `marlin g migration` drafts the change. `insertable`
  and `updatable` leave columns out of the generated `INSERT` and `UPDATE`, so a component can
  read a default, a trigger's value or a generated column. `marlin db sync` now records column
  sizes (`character varying(80)`, `numeric(19,4)`) and comments; sync again to check them.
  `@Column` on a MongoDB document fails the build, naming `@Field`.
- **Money and currency (ADR 0083, phase 1):** `marlin add money` adds marlin-money. `Money` is an
  amount and its `Currency`, always at the currency's decimals: arithmetic in one currency,
  a `RoundingMode` for anything that makes more decimals, `split` and `allocate` that never lose
  a minor unit, `ExchangeRate` values, minor units for payment providers, and formatting by
  locale. `Currency` holds the ISO 4217 table and the currencies an app declares under
  `marlin.money.currencies`. In JSON the amount is a string (`marlin.money.json: minor-units`
  for whole minor units); `@Positive`, `@MinMoney`, `@MaxMoney`, `@Currencies` and `@InCurrency`
  check request bodies; OpenAPI, AsyncAPI and the TypeScript client know the type. New page:
  [Money and currency](docs-site/docs/techniques/money.md).

- **Records from a field list (ADR 0070):** `marlin g entity transaction amount:decimal
  'type:enum(DEPOSIT,WITHDRAWAL)' 'note:text?' --migration --repo` writes the record with its
  imports and annotations (`@Table` or `@Document` from the app's database, `@CreatedAt`,
  `@UpdatedAt`, `@Version`, `@DeletedAt` and `@TenantId` from field names), its enums, the
  migration and the repository. `g dto`, `g event`, `g enum`, the new `g config` and `g res` take
  the same fields; a resource's requests, service, migration and controller test follow them.
  `marlin g field` and `marlin remove field` change a record and draft the `ALTER TABLE`;
  `g entity --from-table` reads a record from `db/schema.json`; `customer:ref(Customer)` writes
  the key and its foreign key. `marlin g entity --types` lists the types. New page:
  [Generating records from fields](docs-site/docs/cli/records-from-fields.md).

- **Fix:** a MongoDB repository in a different package from its module failed to compile:
  `<Repository>_Impl` is public now.

- **createQueryBuilder mistakes fail the build (ADR 0086, phase 3):** the javac plugin checks
  each builder chain written in one expression: constant strings, aliases, properties and
  relations, parameters and their types, what the terminal returns, the record it reads into,
  and updates without a `where`. The build and the runtime read the strings with one tokenizer
  and give the same messages.

- **A query builder with TypeORM's syntax (ADR 0086, phase 2):** every repository has
  `createQueryBuilder("order")`, with TypeORM's `where`, `andWhere`, `orWhere` and `Brackets`,
  `:name` and `:...names` parameters, `innerJoin`, `leftJoin` and their `...AndSelect` forms,
  `select`, `addSelect`, `groupBy`, `having`, `orderBy`, `skip`, `take`, `setLock`,
  `withDeleted`, `getMany`, `getOne`, `getOneOrFail`, `getManyAndCount`, `getCount`,
  `getExists`, `getRawMany`, `getRawOne`, `getSql`, and `update()`, `delete()`, `softDelete()`
  and `restore()`. The strings become the typed `select()`'s query, filters included, and a
  string can't carry SQL of its own; mistakes fail with the fix when the query runs. Joined rows
  load into a result shape: `getMany(BookWithChapters.class)`. Generated metamodels gain
  `RELATIONS`, and `TableModel` a `relations` component. New page:
  [Query builder (TypeORM syntax)](docs-site/docs/data/query-builder.md).

- **Row locks, bulk updates and subqueries in `select` (ADR 0085, phase 3):** `forUpdate()`,
  `forNoKeyUpdate()` and `forShare()`, with `skipLocked()` or `noWait()`, lock the rows a select
  returns, and refuse to run outside a transaction. A repository's `update().set(...).where(...)`
  changes rows in one statement, keeping `@Version`, `@UpdatedAt` and `@UpdatedBy` as
  `update(entity)` does; it needs a `where` or `all()`. `hardDelete()` removes rows of a
  soft-delete entity. `Order_.customerId.in(customers.select(Customer_.id).where(...))` filters
  by a subquery, and `Customer_.orders.exists(...)` by a related row, with the related table's
  tenant and soft-delete filters. The build checks each of these chains. `Condition.sql()` and
  `params()` now refuse a condition with a subquery, whose SQL only a query can write. New page:
  [Row locks and bulk updates](docs-site/docs/data/locks-and-updates.md).

- **Projections and aggregates in `select` (ADR 0085, phase 2):** a record declared in a
  repository is read by `select(Record.class)`, its components taking the entity's columns of
  the same names, or the values `columns(...)` gives in order. Properties gain `count()`,
  `countDistinct()`, `min()` and `max()`; number properties are now `NumberProperty`, with
  `sum()` and `avg()` typed as Postgres returns them. `groupBy`, `having`, `distinct()` and
  `page` work on projections, and `select().aggregate(Order_.total.sum())` reads one value. The
  build checks the record, its components, the types in `columns(...)`, ungrouped columns and
  aggregates in `where`; chains held in variables are checked when they run. Generated
  metamodels change: number properties have the new type, and every property takes a reader.
  `Ordering` holds an expression; `ordering.property()` still returns the property.

- **Query mistakes fail the build (ADR 0086, phase 1):** marlin-processor now carries a javac
  plugin that reads method bodies after javac has type-checked them. Its first check: a
  relation path's column used without the path's join, such as
  `books.select().where(Book_.author.name.eq("Ada")).list()`, is a build error naming the join to
  add. `marlin new` and workspaces turn it on in `compileJava`; an app made earlier adds:

  ```kotlin
  tasks.named<JavaCompile>("compileJava") {
      options.compilerArgs.add("-Xplugin:Marlin")
  }
  ```

  Without the flag, the same check runs when the query does.

- **`select()` joins through relation paths (ADR 0085, phase 1):** each relation of an entity is
  a path in its metamodel, such as `Book_.author` and `Book_.chapters`, found from the
  repository's result shapes, the foreign keys in `db/schema.json`, or (without that file) a
  component such as `customerId`. `join` and `leftJoin` follow a path, and its properties (`Book_.author.name`)
  filter and order like the entity's own. Each root row comes back once, even through a to-many
  join; the joined table's tenant and soft-delete filters are part of the join; `count`,
  `exists`, `page` and `delete` filter through the joins. `into(BookDetails.class)` loads a
  result shape for the rows. A select without joins writes the same SQL as before.

- **MCP servers deny by default, like routes (ADR 0006, amended):** `McpServer.mount(app, path)`
  registered its route without the app's access check, so a server mounted without a guard let
  anyone call every tool. `mount(app, path)` now needs a signed-in caller, `mount(app, path,
  rule)` takes an `AccessRule` such as `AccessRule.authenticated().anyRole("AGENT")`, and
  `mountPublic(app, path, guards...)` is the explicit way to serve it without one. The
  `mount(app, path, guards...)` overload is gone: pass a rule, or use `mountPublic` with the
  same guards. The support-agent example signs MCP clients in with an API key.
- **`marlin add ai` writes `ai/AiModule`,** which provides the `ChatModel` from
  `ANTHROPIC_API_KEY` and `ANTHROPIC_MODEL`, and gives tests placeholder values so they start.
  Before, every app wrote that module by hand.
- **A missing setting read from a variable names that variable:** with `model:
  ${ANTHROPIC_MODEL:}` in `application.yml`, the error said to set `AI_ANTHROPIC_MODEL`; it now
  says to set `ANTHROPIC_MODEL`, the variable the file reads.

- **First steps shows the Dev UI:** the Modules section of the new app in part 1, and the SQL
  section with the bookmarks table open in part 2. With them, every page follows the docs
  outline (ADR 0071, phase 3 built).
- **The AI and agents docs follow the outline (ADR 0071, phase 3):** agents inside your app and
  coding agents now have a page each. The agent example compiles against marlin-ai (the old one
  used methods it doesn't have), and the MCP page warns that `/mcp` needs a guard.
- **The Deployment pages follow the docs outline (ADR 0071, phase 3):** each has a quick start,
  configuration, testing, a comparison with Spring Boot and NestJS, errors captured from real
  runs, and related pages. The Kubernetes page now explains the probes, the drain before a pod
  stops, the locked-down container, resources and settings.
- **A service added later reaches the dev overlay's settings:** after `marlin add redis` (or
  another service), `marlin add kubernetes` updated `k8s/overlays/dev/secrets.env.example` but
  never `secrets.env`, so `kubectl apply -k k8s/overlays/dev` started the app without
  `REDIS_URL`. The keys `secrets.env` lacks are now appended with the dev services' addresses;
  lines already there are never changed.
- **`marlin add deployment` brings `compose.yaml` up to date as well as `k8s/`:** it skipped the
  Docker step whenever the app had a Dockerfile, so an app made with `marlin new` that later got
  `marlin add postgres` or `redis` got the service in its Kubernetes files but not in
  `compose.yaml`. It now writes or updates `compose.yaml` for the app's services, and keeps a
  Dockerfile or `compose.yaml` you've edited.
- **The Microservices pages follow the docs outline (ADR 0071, phase 3):** Kafka, gRPC and
  service discovery each have a quick start, a comparison with Spring and NestJS, build and
  startup errors captured from real runs, and related pages. Service discovery adds a settings
  table and a test of failover between instances.
- **Two Kafka build errors name a fix that works:** a `@Consumer` taking a JDK type such as
  `String` was told to add `@Event` to `String`; it's now told to take an `@Event` record
  (`marlin g event <name>`). Two consumers of one topic in the app's group are told the exact
  annotation, such as `@Consumer(group = "audit")`, named after the second consumer's class.
- **The CLI page follows the docs outline (ADR 0071, phase 3):** commands grouped by task, every
  capability listed, a quick start, `marlin.yml` and colour settings, a comparison with the Nest
  CLI and Spring's tools, and errors captured from real runs.
- **Generated tests of a route that needs an existing row pass when its create is
  idempotent:** `marlin g test` made the row with a POST that left out the `Idempotency-Key`
  header the create route requires, so the setup got 400 and the test failed. The setup call now
  sends the header too.
- **`marlin add` suggests the capability you meant:** `marlin add mongodb` now says "Did you
  mean mongo?" before the list of capabilities, as do near misses such as `redsi` and
  `postgresql`.
- **The APIs and clients pages follow the docs outline (ADR 0071, phase 3):** the OpenAPI page
  covers the served `/openapi.json` and Swagger UI and what the code puts in them, before the
  contract commands. The query cache has its own page, with React, Vue, Svelte and Angular.
  Both client pages have tests that run in Node with a fake `fetch`.
- **`marlin ts-client --from` says what to do when the app can't be reached:** it printed curl's
  error alone. It now says to check the address and that the app is running, where `marlin dev`
  serves the contract, and what other profiles need. An unexpected status says to check that
  `--from` is the app's own address.
- **A scaffolded request no longer requires fields the server supplies:** a required `id`
  marked `readOnly: true` became `@NotNull UUID id` in the request record, so creating a resource
  without an id answered 400, though the contract linter had allowed it. `marlin scaffold` now
  uses the linter's rule: the id, `readOnly`, `x-marlin-computed`, a default, the tenant and the
  audit fields aren't required.
- **A requested route that isn't built yet is told to be built:** `marlin contract check
  --requested` told a route the frontend's contract asks for to "keep it on orders until frontend
  stops calling it", a fix meant for one service calling another. It now says to add the route,
  or to record the difference in `contract-exceptions.yaml` with a reason.
- **The Fundamentals pages follow the docs outline (ADR 0071, phase 3):** each has testing, a
  table for readers coming from Spring Boot or NestJS, errors captured from real builds, and
  related pages. The request lifecycle now gives the real order (the access check runs before
  interceptors and binding), the wiring page shows generated code from a real build, and the
  servers page no longer lists server-sent events as planned.
- **An engine name that isn't one says so:** `marlin.server.engine: netty` was told to add
  `dev.blackmarlin:marlin-server-netty`, which doesn't exist. Now the error names Black Marlin's
  engines (helidon and jdk) and the one the app would use without the setting.
- **`@Default` on a primitive in a `@Builder` record names a fix that compiles:** the error said
  to write `if (quantity == null)` for an `int`. It now says to make it `Integer` first, since an
  unset `int` is 0 and can't be told from one set to 0.
- **Two providers of one interface give one error:** a provider that asks for an interface two
  providers implement was told to "inject the one you want", and then, wrongly, that the module
  doesn't provide the interface. Now only the first error is reported.
- **A workspace that can't download Black Marlin is told how to use Maven Local:** `marlin build`
  and `marlin remove` in a workspace whose `settings.gradle.kts` reads Maven Central only now say
  the version isn't on Maven Central yet and to add `mavenLocal()` there, as standalone apps were
  already told. `marlin remove` says it instead of "Fix that".
- **A database that's down answers 503, and one exception covers every store** (ADR 0082):
  - `DatabaseException` (core) is the parent of `DataException` and the new `MongoDataException`,
    so one `catch` or `ErrorMapper` handles Postgres and MongoDB. MongoDB repositories and
    transactions no longer let the driver's `MongoException` or an `IllegalStateException` out.
  - When it's `unavailable()` (no connection free, a refused connection, SQLSTATE class 08,
    `53300`, `57P01`, `57P03`, or MongoDB with no server in time), an uncaught one answers 503
    with `Retry-After: 5` (`marlin.data.retry-after`) and gRPC `UNAVAILABLE`, instead of 500.
    Outside dev the detail is "The database is unavailable. Try again shortly."
  - A pooled connection the server ended (`57P01`) is closed instead of going back to the pool.
- **`marlin add` and `marlin g` keep `@Module(...)` readable:** when a class
  added to a module would make a line longer than 100 characters, each key goes on its own line,
  and a list still too long goes one class per line, where later classes join it. Before, the
  annotation grew on one line. Generated `Main` and `RedisModule` comments fit in 100 too.
- **Recipes in the docs:** five complete apps, each built with the CLI and tested against real
  services in Docker: a multi-tenant SaaS API, sign-in with Auth0, uploads to S3, the outbox with
  Kafka, and a workspace of three services. They have their own sidebar section and navbar item.
- **`marlin dev` and `marlin start` stop their apps when they're stopped:** SIGTERM or SIGHUP,
  such as `kill <pid>` or a closed terminal, now stops each app gracefully before marlin exits.
  Before, only Ctrl+C did, and the apps kept running and holding their ports.
- **`marlin topics` in a workspace lists events from its libraries:** a record in `libs/events`
  is listed as declared there, not in the app that consumes it, and shows even before anyone
  consumes it. In an app, the library events it can publish are listed with their keys; in a
  library, `marlin topics` lists the workspace's topics. Before, an event the apps shared through
  a library showed under its consumer only, and in a library the command failed.
- **`marlin services` and `marlin topics` in a workspace list its apps,** from its root, an app
  or a library (`marlin topics` in an app shows that app's topics). Before, they listed the
  folders beside the workspace, with the workspace as one service.
- **`marlin g client catalog` in a workspace with a `catalog` app finds it by name:** it writes
  `service: catalog`, which `marlin dev`, a discovery module or Kubernetes resolves, and the
  catalog's address in `application-test.yml` for tests to replace with a `StubServer`. Before,
  it wrote `url: ${CATALOG_URL:http://localhost:6276}`, which in a workspace could be the app's
  own port.
- **`marlin g consumer --event OrderPlaced` finds an event in a workspace library** the app
  uses, such as `libs/events`, and imports it from there. Before, it only looked in the app.
- **`marlin g event` in a library compiles:** it adds `compileOnly("dev.blackmarlin:marlin-kafka")`
  for `@Event` and `@Key`, and says the apps that publish or consume the event need
  `marlin add kafka`. Before, it pointed to `marlin add kafka`, which a library refuses.
- **The Kafka client's start-up lines are quiet by default:** its config dump, version and
  metrics lines for every producer, consumer and admin client no longer fill the console and the
  test reports. `org.apache.kafka` logs at WARN, so connection trouble still shows;
  `marlin.log.levels.org.apache.kafka: info` brings the rest back.
- **Test an API that takes Auth0 or Keycloak tokens with real tokens:**
  `StubOidcProvider.accessToken(user, audience)` signs an access token with the stub's key, so an
  app whose `auth.issuer-uri` is the stub checks it the way it checks the provider's: discovery,
  signature, issuer, audience, expiry, and the roles and permissions claims you map.
- **A duplicate's 409 reads as words, or as your own message:** "Another bookmark already has
  this owner ID and URL." instead of "Another Bookmark already has this ownerId and url", on
  Postgres and MongoDB, and `@Unique(message = "You've already saved this link.")` replaces it.
  The `errors` list still names each field. The other constraint 409s name the entity the same way.
- **jte: a param the model leaves out is a warning in dev.** With reload on, a `@param` without
  a default that the View has no key for is logged once, with `.with(...)` and the default to
  add, instead of rendering as nothing without a word.
- **Audit lines on the console don't repeat themselves:** `account.sign-in failure  target=acc-1
  reason=wrong-password`, without `action=` and `outcome=` after the summary that already says
  them. JSON logs and the Dev UI keep every field.
- **A failed start reads as one line:** an app started from `main` logs Marlin's own startup
  errors (a setting it can't read, a database that doesn't answer, a failed migration) as
  `Couldn't start: <message>` without the stack trace, and exits with 1 even when threads have
  started. Bugs such as a `NullPointerException` keep their stack trace;
  `MARLIN_STARTUP_TRACE=true` shows it for every error.
- **`Response<T>` (ADR 0075):** a route chooses its status and headers as it runs with
  `Response.ok`, `created`, `accepted`, `noContent`, `redirect`, `seeOther` or `status`, and
  `.header`, `.location`, `.eTag`, `.cacheControl` and `.cookie`. `@Status({200, 202})` lists the
  statuses it answers, default first; OpenAPI documents each with the body's type, `marlin routes`
  shows them, and a status the route doesn't list is warned about once in dev and test. The build
  rejects `Response` without a body type, `Response<View>` and `Response<Download>`, and a
  `@Status` list that's empty, repeats a code or holds a code that isn't an HTTP status; it warns
  when `@Status` lists an error or several statuses on a route that can't choose. `ctx.respond`
  sends one from any handler.
- **Docs:** the Controllers page's CSV example set its type with `ctx.contentType`, which doesn't
  exist; it sets the `Content-Type` header.

- **The Techniques pages follow the docs outline (ADR 0071, phase 3):** each has a quick start with
  the real `marlin add` output, an example and test from the First steps app, a table for readers
  coming from Spring Boot or NestJS, and the real messages for common mistakes.
- **`Metrics` can be injected without a provider:** the app registers it at startup and the Ops
  page said to inject it, but the build failed with "doesn't provide it".
- **A failed jte render names the model value:** "bookmarks is a String, but pages/stats.jte
  declares @param long bookmarks", or "the model has no bookmarks", instead of "error at
  pages/stats.jte:1". It's checked only after a render fails, so params with defaults are fine.
- **A bad schedule from configuration names its setting:** the startup error ends "Its schedule
  reads shelf.report.at.", and names the job once. A zone given as a city, such as `Lagos`, is
  answered with its region, `Africa/Lagos`, in the build and at startup.
- **A webhook route without access rules is told to be `@Public`:** senders don't sign in, and
  `@VerifyWebhook` checks the signature. A refused signature's log line also names the
  `marlin.webhooks.incoming.<name>.secret` setting to check; the sender's 401 doesn't.
- **`@Worker` errors suggest the worker's own payload:** `run(ImportJob job)` rather than
  `run(Email email)`, and payload types are shown without packages ("a List<CreateBookmarkRequest>
  payload", "an int payload").
- **Event stream route errors name the controller:** "BookmarkEventsController.watch opens an event
  stream", like the other route checks.
- **A metric tag without a value says how to give one:** "1 string was given: [via]. Give each tag
  name a value, such as "plan", "pro"."
- **Modules `marlin add` creates have their imports in order:** the app's own imports came after
  `dev.blackmarlin` ones in FlagsModule, LocksModule and MailModule, and MailModule had no blank
  line before its comment.
- **Duplicate job, worker, leader and listener names read `Feed.read`,** not `com.x.Feed#read`, and
  a class that fails a check isn't also warned as unlisted.
- **A validated list as a `@Body` is one error, without packages:** "@Body List<String> isn't
  supported yet", with the record to write instead.
- **A client parameter without an annotation suggests `@Query`** when the path has no place for
  it, along with `@Header` and `@Body`.
- **An `@HttpClient` a module builds with `@Provides` isn't warned as unlisted.**
- **A failing service names the client's retries setting:** a 5xx from a named client points at
  `marlin.clients.<name>.retries`.
- **A file of the wrong type lists the accepted ones readably:** "image/png, image/jpeg or
  image/webp".
- **A nested form field's type is named without packages:** "can't be AvatarForm.Crop".
- **A missing provider in an incremental build points at the module:** javac reads unchanged
  classes from class files, which have no position, so the error had no file or line.

- **The Data pages follow the docs outline (ADR 0071, phase 3):** each has a quick start, testing,
  a table for readers coming from Spring Boot or NestJS, and the real messages for common mistakes.
  The Caching page's test now stores a product before reading it twice.
- **A MongoDB finder with a misspelt component says which word and suggests the closest:**
  `findByEmial refers to 'emial', which isn't a component of Order (did you mean email?)`, with the
  components and suffixes listed, as Postgres repositories already said.
- **Redis's "can't reach" message ends with one full stop:** the driver's reason ended with its own,
  so the message read "localhost:6390..".
- **A drafted migration's header says what it drafts:** it said foreign keys and indexes weren't
  drafted, but the draft writes the keys result shapes follow and the declared indexes.
- **`marlin g en` and `marlin g repo` write data classes in a Postgres app:** `g en` writes a
  `@Table` record and `g repo` a `@Repository` interface on it, with its module importing the
  `DatabaseModule`, as `marlin g res` does. They wrote a plain record and an empty class before.
- **A `@CacheEvict` error names its file and line:** an eviction of a cache nothing fills was
  reported without a position, because the check ran in the last round on a stale element.
  Warnings made in the last round look their element up again too.
- **A duplicate value reads "Another Order already has this email":** the 409 said "A Order with
  this ... already exists", with the wrong article for names that start with a vowel. Postgres
  and MongoDB repositories both use the new wording.
- **`@Encrypt` on a text column names the fix:** the build called the component a `byte[]` and
  asked to make it a String, which it already was. It now says the value is stored encrypted, as
  `bytea`, and to change the column or remove `@Encrypt`.
- **The Security pages follow the docs outline (ADR 0071, phase 3):** each has a quick start,
  testing, a table for readers coming from Spring Boot or NestJS, and the real messages for
  common mistakes. The example `@Provides Encryptor` method is now static, as modules need.
- **`marlin add` says "Created" for new files:** it said "Updated" for every file it wrote. The
  JSON output lists the new files under `created`.
- **A controller's mistake is reported once:** an access rule error on a controller, such as
  `@Roles({})`, was printed once for each of its routes.
- **The Overview pages follow the docs outline (ADR 0071, phase 3):** each has a quick start, a
  Testing section with a test that was run, a table for readers coming from Spring Boot or
  NestJS, the build errors you're likely to meet with their fixes, and related pages.
- **`marlin g test` declares `throws Exception` where it must:** a generated test that calls a
  method declaring a checked exception, such as an interceptor's `intercept`, didn't compile. The
  metadata now marks those methods with `"throws": true`.
- **`marlin g itc` writes an interceptor:** it wrote a middleware class named `...Interceptor`.
  Now it implements `Interceptor`, is listed in the module's providers, and the note says to apply
  it with `@UseInterceptors` or `.useInterceptor(...)`.
- **`TestApp.builder(...).configure(...)` applies Main's setup in tests:** middleware, interceptors
  for every route or a global prefix, which tests started from a module didn't have. The test
  profile, test resources and overrides still apply.
- **A missing provider names the module to change:** when an imported module provides a class
  but doesn't export it, the build says to add it to that module's exports; when another module
  exports it, the build says to import that module. A provider with several public constructors
  is now reported once, not again by everything that injects or exports it.
- **Coming from Spring Boot, NestJS and Express (ADR 0071, phase 3):** three pages that put the
  same feature side by side in both frameworks, map the names you know to Marlin's, and say
  what works differently and what isn't here yet.
- **First steps, a tutorial in six parts (ADR 0071, phase 3):** build Shelf, a bookmarks API,
  from `marlin new` to a production run in Docker: a Postgres resource, validation and unique
  values with schema checks, accounts with per-account queries, the TypeScript client, and the
  image. Its code is `examples/first-steps`, which CI builds and tests.
- **`marlin add` says when the schema snapshot needs a sync:** a capability that copies
  migrations (accounts, flags, webhooks, ...) into an app with `db/schema.json` now says to run
  `marlin db sync`, instead of leaving it to the next build to stop.
- **The 401 message reads as one sentence:** "Sign in first: send an Authorization: Bearer
  <token> header, sign in for a session cookie or send an X-Api-Key header." The session's hint
  no longer repeats the bearer one.
- **A failed check no longer blames a library:** when a module of the app failed a check, the
  build also warned that it "comes from a library built without this version of the processor".
  The app's own modules are now never taken for a library's.
- **The SQL workspace edits rows, completes names and draws plans (ADR 0074, W2):** with writes
  on, table tabs edit a cell in place, add a row, duplicate one and delete one. Each change targets
  its row by the whole primary key and waits in the open transaction for Commit; **Uncommitted
  changes** lists every waiting statement, and a change that fails undoes only itself. Views,
  tables without a primary key and computed columns stay read-only, and the table says why. The
  editor completes tables after `from` and `join`, columns after an alias, and keywords. **Explain**
  shows the plan as a tree, with each step's own time and rows against the estimate, and marks the
  slowest step and estimates off by 10× or more. A **Text** toggle shows it as psql prints it.
- **The Dev UI has an SQL workspace, and a dark theme (ADR 0074, W1):** a new **SQL** section
  lists every schema, table and view beside an editor, like a database client. Tables open in tabs
  a page at a time, sorted and filtered by Postgres from a filter row under the headers, with a
  Structure view. The editor highlights SQL, runs the statement at the caret (Ctrl/⌘+Enter), all of
  them, or explains one, and keeps tabs and history in the browser. Results show column types,
  sort, resize, copy a cell or the rows as CSV, TSV, JSON or inserts, and open long values in full;
  errors underline where Postgres stopped. The whole Dev UI takes the docs' colours, follows the
  system's light or dark theme, and has a switch. The SQL console's safety rules are unchanged.
- **The landing page shows more of the real thing:** the terminal types out the `marlin` session
  (once, skippable, still with reduced motion), a screenshot of the Dev UI's Routes view shows who
  may call each route, and a section links to the code, the decisions behind each feature, the
  contributing guide and the roadmap.
- **`marlin` no longer crashes when its output is cut short:** piping a command into a reader that
  stops early, such as `marlin routes | head -1` or `grep -q`, made it panic with "Broken pipe" and
  exit with status 101. It now stops printing and exits normally.
- **`marlin java` installs Java 25 (ADR 0073):** `marlin java` shows the Java Gradle and your IDE
  will use and whether it's new enough; `marlin java install` installs Eclipse Temurin 25 through
  SDKMAN, Homebrew or winget, offering SDKMAN when there's none, and shows each command before it
  runs; `marlin java use 25` pins it for a project in `.sdkmanrc`, or everywhere with `--global`.
  `marlin new` and `marlin doctor` name the command when Java is missing or old, and Getting
  started has an Install Java section for developers coming from Node.
- **The docs site has a theme of its own and a new landing page (ADR 0071, phase 2):** the
  logo's ink and one blue, IBM Plex Sans and JetBrains Mono (self-hosted), and light and dark
  themes that meet WCAG AA. The landing page shows a real `marlin` session, a module beside the
  wiring the build writes for it, and a real compile error with its fix.
- **The docs site is reorganised (ADR 0071, phase 1):** sections in the order you learn them
  (Introduction, Overview, Fundamentals, Data, Security, Techniques, Microservices, APIs and
  clients, CLI, Deployment), with search. The long security, data and deployment pages are split
  into a page per topic, so accounts, second factors, one-time codes, devices, sign-in with
  identity providers, and native images each have their own. Old URLs redirect to the new pages.
- **MongoDB repositories allocate less per document (ADR 0046, phase 4):** each write looked up
  its `@CreatedAt`, `@UpdatedAt`, `@Version` and other fields with a stream over the document's
  fields, several times per document, and each read built a map of references for documents that
  have none. Inserting 1,000 documents allocated 3.7 MB, against 2.3 MB with the driver by hand;
  it now allocates 2.5 MB, and reading one document allocates what the driver does.
- **MongoDB updates take one round trip (ADR 0046, phase 4):** `update` read the stored document
  before replacing it, to keep its creation fields and check its version. The write now does both:
  its filter holds the version you read and the tenant, and documents with `@CreatedAt` or
  `@CreatedBy` are replaced through an update pipeline that keeps those fields as stored. It reads
  only when nothing matched, to tell a 404 from a 409.
- **MongoDB lists use your index again (ADR 0046, phase 4):** `select().orderBy(...)` added
  `_id` to the sort, which no index built for the sort you asked for can serve. MongoDB then read
  and sorted every match to return a few: the 50 newest of 25,000 matching orders examined
  25,000 documents instead of 50. `list()` and `first()` now sort by exactly the keys you give.
  Pages still add `_id` so their order is stable, now in the last key's direction, so an index
  that ends with `"id desc"` serves them; the MongoDB guide says when to add it.
- **`benchmarks/data/run.sh --mongo`** compares marlin-mongo's generated repository and codec
  with the MongoDB Java driver by hand, on the same five operations against its own MongoDB
  container.
- **One round trip per statement with nulls and JSON (ADR 0046, phase 4):** a parameter without a
  type (a Java `null`, or JSON sent as `OTHER`) made Postgres' driver describe the statement, and
  from then on every run of it on that connection sent an extra `Sync` and waited for it: two
  round trips instead of one, null or not. Every insert or update of an entity with a `@Json`
  column paid it, and so did statements that ever bound a null. Generated repositories now send
  each nullable column's null with its type, and `Db` sends `Sql.json` and null `Sql.array`
  values typed. In your own SQL, `Sql.typed(value, "uuid")` does the same for a value that can be
  null. `tests/data` counts the driver's round trips for updates alternating a null and JSON: 20
  for 10 updates and 10 inserts, 40 before.
- **Inserts without a null parameter (ADR 0046, phase 4):** generated repositories wrote
  `coalesce(?::timestamptz, now())` for a `@CreatedAt` column and bound a null when the row had
  no time, which made each insert slower than the same insert written by hand. A row without one
  now gets `now()` in the SQL; a row that brings its own (an import) binds it. `insert`,
  `insertAll` (rows may mix) and `upsert` all do this. A quiet run of `benchmarks/data` will give
  the numbers.
- **`benchmarks/data/run.sh --prof <profiler>`** runs the suite with a JMH profiler, such as
  `gc` for the bytes each operation allocates.
- **Second factors and one-time codes are features of their own (ADR 0072):** `marlin add
  accounts` now writes accounts, tokens and cookie sessions only: no second-factor routes or
  tables, and no encryption keys to set. `marlin add mfa` adds second factors: `mfa/MfaModule`,
  which provides a `SecondFactorSetup` that marlin-accounts connects to `Accounts` as the app
  starts, `MfaController` with the sign-in, step-up and `/auth/me/mfa` routes, its test, and the
  `marlin_second_factors` and `marlin_recovery_codes` tables. `marlin add otp` adds `OneTimeCodes`
  on the database for an app's own flows, with or without accounts. `OneTimeCodes`,
  `OneTimeCodeStore`, `InMemoryOneTimeCodeStore` and `DatabaseOneTimeCodeStore` move to the new
  `marlin-otp` module, package `dev.blackmarlin.otp`; change your imports. In an app without MFA,
  `marlin add devices` lets a signed-in account sign out its other devices without a second
  factor, and `marlin add mfa` asks for one again. In the TypeScript client, `completeSignIn` moves
  from `api.accounts` to `api.mfa`. Apps whose `AccountsModule` calls `.secondFactors(...)` keep
  working.
- **Faster container starts with the AOT cache (ADR 0046, phase 3):** the Dockerfile `marlin add
  docker` writes now trains Java's AOT cache while the image builds and starts the app with it.
  Training is the new `--marlin.aot.train=true`: the app starts on a free local port, answers a
  few hundred requests and exits, with no migrations, no `onStart` and none of production's
  settings (an unset `${VAR}` reads as empty there, and an app that still can't wire trains the
  framework alone). `marlin add docker` updates a Dockerfile you haven't edited; in one you have,
  add the two lines from the deployment guide. If you set `JAVA_OPTS` yourself, keep
  `-XX:AOTCache=/app/app.aot` in it. In the frameworks suite, the first response came 1,011 → 412
  ms after launch and idle memory went 196 → 131 MB (run `2026-12-25-1414`, each app started at
  full speed).
- **Native images work (ADR 0046, phase 3):** `marlin add native` and `marlin build --native`
  now build an app that runs: Marlin's logging, Helidon's service registry, the records Jackson
  reads and the profile files are all declared for GraalVM, the processor writing the records' list
  at compile time. `marlin add native` adds `nativeImageCompileOnly("dev.blackmarlin:marlin-native")`
  and the GraalVM plugin 1.1.21 (0.10.6 broke Gradle's configuration cache); in an app that already
  has native, add both by hand. CI builds hello-modules and a generated app natively and checks them
  over HTTP (`scripts/native-check.sh`). In the frameworks suite, the native app answered first in
  91 ms (1,106 on the JVM) and idled at 37 MB (196), run `2026-12-25-1550`.
- **Request bodies cost their size (ADR 0046, phase 2):** reading a body used to allocate 16 KB
  however small it was; it now reads into an array the size of the Content-Length. A request
  with a JSON body allocates 71% less in process (21,821 → 6,261 bytes, JMH). JSON responses are
  written straight to UTF-8 bytes, without a String in between, and `@Mask` no longer needs a
  scoped value bound per response: 140 to 230 bytes less on every request.
- **Deployments (ADR 0068, phase 1):** `marlin add deployment` (or `marlin new --deploy
  kubernetes`) makes the GitHub Actions or GitLab pipeline deploy an environment per branch:
  merging into `develop` deploys dev, `staging` deploys staging, and `main` deploys prod after
  approval, reusing the image staging ran when the source tree is the same. Other branch names go
  in `--dev-branch`, `--staging-branch` and `--prod-branch`; `--flow trunk` deploys main to staging
  and `v*` tags to prod instead. It creates the local `develop` and `staging` branches and never
  pushes. Every job runs `k8s/deploy.sh`, which checks the environment's settings against
  `secrets.env.example`, applies the overlay, and rolls back a rollout that fails; in a workspace,
  dev applies the root `k8s/dev` once with every app. `marlin remove deployment` stops it.
  `marlin add kubernetes` writes a staging overlay, and the prod overlay no longer names a
  placeholder registry.
- **Deployments are tested on a real cluster:** `scripts/deploy-check.sh`, which CI runs, deploys
  a generated app to a throwaway kind cluster with `k8s/deploy.sh`: dev with its own Postgres,
  staging with its settings given like the pipeline's secret, and a broken staging deploy that must
  be rolled back while the version before keeps answering. `k8s/deploy.sh` reads
  `ROLLOUT_TIMEOUT` (300s by default) for how long an app may take to become ready.
- **A workspace's development cluster runs each service once:** apps' dev overlays used to each
  run a Postgres (and Redis, Kafka, MongoDB) under the same name, so applying two of them clashed
  and only the first app's database was created. Now `k8s/dev` at the workspace's root includes
  every app's dev overlay and runs each service once, with a Postgres database per app, like
  the root compose.yaml. `marlin add kubernetes` deletes the apps' old service files while
  unedited.
- **Builders and withers for records (ADR 0067):** `@Builder` generates `OrderBuilder`
  (`builder()`, `from(order)`, `build()`), and `@With` generates `OrderWith`, whose
  `withStatus(...)` and other withers return a copy with one component changed; the record adds
  `implements OrderWith`. Both are plain generated Java that calls the canonical constructor, so
  the compact constructor's defaults and checks still run, with nothing reflective at runtime.
  `marlin g builder Order [--with]` and `marlin g with Order` add them to a record, and
  `marlin remove builder|with Order` takes them away.
- **Faster routing (ADR 0046, phase 2):** finding a route no longer compares the request with
  every route or splits route paths per request. Routes without parameters are looked up by path,
  routes with parameters are grouped by length and first segment, and nothing is allocated until
  a route matches. Among 500 routes, a literal path went from 317 KB allocated per lookup to 32
  bytes; a request with a path parameter allocates 41% less, and a 404 53% less (JMH, in
  process). The duplicate-route check at startup no longer runs a regular expression over every
  route for each route added.
- **Less work per request (ADR 0046, phase 2):** request IDs no longer go through
  `String.format`, ETags reuse one SHA-256 digest instead of looking one up per response, and a
  request no longer builds server-sent event state it never uses: about 600 bytes less allocated
  per request (plaintext 4,488 → 3,903 bytes in JMH, in process). Response headers are no longer
  copied before routing in case an error handler needs the earlier ones: about 250 bytes less
  again (plaintext 3,643 bytes).
- **Engine SPI: `Exchange.respond` takes `ResponseHeaders`** instead of a map of lists, so the
  headers Marlin built reach the engine without a copy: about 600 bytes less per request again
  (plaintext 3,047 bytes in JMH, in process). An engine of your own needs the new signature: send
  `headers.forEach(name, value)` as one line each and each of `headers.cookies()` as its own
  `Set-Cookie` line.
- **413 on the JDK engine when the app closes the body:** a handler that reads the body in
  try-with-resources closed the JDK server's stream when the read hit the size limit, which
  stopped Marlin draining the rest, so a client still sending could get a connection reset instead
  of the 413. Closing the body no longer closes the JDK stream; the server does that when the
  exchange ends.
- **Measuring performance (ADR 0046, phase 1):** every benchmark's `run.sh` now checks the
  machine first and refuses to record on a busy, throttled, battery-powered or Low Power Mode
  machine unless `--force`, which marks the report. `benchmarks/jmh` adds JMH micro-benchmarks
  of the request path in process, routing and JSON, each with bytes allocated per operation; CI
  runs them once each. `tests/engines` gains an allocation-per-request test against a recorded
  baseline, and `benchmarks/PROFILING.md` shows contributors how to profile with JFR and
  async-profiler and how to propose a speed-up. The frameworks suite waits before each app for
  the CPU to come back to full speed (`--cool <seconds>`, default 600), since the app before heats
  a laptop, and its report says whether each app kept full speed.
- **marlin seed (ADR 0060, phase 1):** fills the dev database with made-up rows from the
  `@Table` records: parents before the tables that point at them, many-to-many tables too, values
  that fit each column's type and size, enum constants and `@Stored` codes, new values for unique
  columns, and encrypted columns that decrypt. `--count` sets the rows per table and `--seed 42`
  gives the same rows again. `marlin g seed <name>` writes a `Seeder` for rows the app needs by
  name, which runs first. It refuses the prod profile. Apps can add their own one-off commands
  the same way: `app.command(name, description, work)` runs with `--marlin.run=<name>` after the
  migrations, instead of listening.
- **Clearer error for a missing Db:** a provider other than a repository that needs a `Db` is no
  longer called a `@Repository` in the build error.
- **Building some apps of a workspace:** `marlin build --project orders` builds and tests one app
  and the libraries it uses; `--project orders,billing` builds several, as `marlin test`, `lint`
  and `clean` do.
- **One compose.yaml per workspace:** `marlin add docker` at a workspace's root writes one
  `compose.yaml` that runs every app with a Dockerfile (in the `apps` profile, each on its own
  port and finding the others by name) and one container per service they use: one Postgres
  with a database per app, made by a `databases` job, one Redis, one Kafka. Apps no longer get a
  `compose.yaml` each, which started a Postgres, Redis and Kafka per app on the same ports; ones
  marlin wrote are deleted while unedited. `marlin add` and `marlin remove` in an app point to
  rewriting it.
- **marlin remove docker, kubernetes, github-actions and gitlab-ci:** deletes the files `marlin
  add` wrote, keeping those you've edited and Kubernetes' `secrets.env`. In a workspace, `marlin
  remove` takes `--project orders,payment` or `--project all` like `marlin add`, and at the root
  removes deployment files for every app. `--project orders` now finds `apps/orders` from the
  workspace's root for every command, and `--project all` outside add, remove and dev says where
  it works instead of naming an empty folder.
- **Libraries refuse connections:** `marlin add postgres`, `mongo`, `redis`, `kafka` and `consul`
  in a workspace library now stop and point to `marlin add ... --project all`. Each app keeps its
  own database, broker settings and secrets; libraries hold shared code, and gRPC contracts.
- **Workspaces, several apps at once:** `marlin g library events --into orders,billing` makes
  several apps use a new library, and `--into all` makes every app use it. At the workspace's
  root, `marlin add postgres redis --project all` adds capabilities to every app, and
  `--project orders,billing` to some. Asking for an app capability at the root now prints that
  command, and an unknown name lists the apps.
- **Feature flags (ADR 0060, phase 1):**
  - **Asking:** `marlin add flags` (after `postgres` and `security`) gives the app `Flags`. `flags.on("new-checkout")` is decided
    once per request, from rules: everyone, roles, tenants, named accounts, or a percentage of
    accounts by a stable hash, so a user doesn't switch between requests. `enabled: false` turns
    a flag off for everyone.
  - **Where flags live:** flags under `marlin.flags` are fixed for the deployment. Flags in the
    `marlin_flags` table change at runtime, through `FlagsController` (admins) or the Dev UI in
    dev, and every change is audited.
  - **Routes:** `@Flag("new-checkout")` on a route or controller answers 404 while the flag is
    off for the caller.
  - **Clients:** `GET /flags` (`api.flags.current()` in the TypeScript client) returns the
    caller's flags without their rules.

- **Webhooks (ADR 0060, phase 1):**
  - **Sending:** `marlin add webhooks` (after `postgres`, `queue` and `security`) gives the app `Webhooks`.
    `webhooks.send("order.paid", data)` POSTs to every endpoint subscribed to the event, signed
    with the Standard Webhooks headers. Deliveries go through the queue and wait for the
    transaction to commit. Failed deliveries are retried with backoff, and an endpoint is turned
    off after repeated failures or a 410.
  - **Endpoints:** a generated `WebhookEndpointsController` lets the app's customers add
    endpoints, rotate secrets (the old one keeps signing for a day), list deliveries and
    redeliver. Secrets are encrypted with `marlin.encryption`.
  - **Addresses:** outside dev and test, endpoints need https and a public address, so a
    customer can't point the app at its own network.
  - **Receiving:** `@VerifyWebhook("stripe")` on a `@Public` route checks the signature and
    timestamp before the handler runs. It covers Standard Webhooks, Stripe, GitHub, Paystack and
    a configurable HMAC. A delivery that was already handled gets 200 without running the
    handler again. The build refuses `@VerifyWebhook` on routes that need a signed-in caller.

- **Networks (ADR 0059, phase 1):** `marlin add network` gives `NetworkContext` the caller's ASN,
  ISP and country from IP database files the app downloads (MaxMind GeoLite2 or DB-IP Lite,
  read by Marlin without a library), Tor exits from the public list (downloaded daily, keeping
  the last list on failure), VPN, proxy and hosting verdicts from a `NetworkIntelligence` you
  provide, and `isNewForAccount()`. Signed-in requests are recorded once per account, device
  and address in `marlin_network_sightings`, written at most every five minutes off the
  request's thread. Devices' last-seen times now move with every request, not only when
  `DeviceContext` is read.
- **Dev UI: Webhooks and Flags (ADR 0060):** apps with `webhooks` get a section listing the
  endpoints and the latest deliveries (state, answer, attempts, error), never a secret. Apps with
  `flags` get a section listing every flag and who it's on for, with a button that turns a
  database flag on or off.
- **Dev UI: Devices and Networks (ADR 0059):** apps with `devices` or `network` get a section
  listing the latest devices or sightings of every account, with the settings and sources
  (new-device rule, IP files and their age, the Tor list, a `NetworkIntelligence`).
- **Devices (ADR 0059, phase 1):** `marlin add devices` (after `accounts`) records the device
  behind every sign-in and writes a `DevicesController`: `GET /me/devices`, renaming, signing one
  device or all the others out (their refresh tokens and sessions stop working), and "remember
  this device", which skips the second factor at sign-in for `marlin.devices.trust-for`.
  `marlin.devices.new-device` decides what a sign-in on a new device does: `allow`, `notify`
  (the default; an email with marlin-mail), `step-up` (a second factor, or an emailed code for
  accounts without one) or `block`. Inject `DeviceContext`, `NetworkContext` or `ClientContext`
  to decide on the caller's device and address in business logic. The generated TypeScript
  client sends a random device key as `X-Device-Id` and the browser's details as
  `X-Marlin-Device`; React Native passes `device: { storage, info }`. CORS allows both headers
  by default.
- **Live changes (ADR 0043, phase 4):** `createCache({ live: true })` refreshes what's on screen
  when anyone changes it, not only this tab. With `marlin.client.changes.enabled: true`, the
  backend sends each successful change's path and `@Changes` tags, and each `@CacheEvict`'s
  cache name, on a server-sent event stream at `/_marlin/changes`, never the data. Each stream
  hears only its tenant's changes and the tags of routes its caller may call; changes reach every
  instance on the broadcast. `LiveChanges.publish(tags)` sends changes from jobs and handlers.
- **ETags (ADR 0043, phase 3):** JSON answers to GET carry an `ETag`, and a request whose
  `If-None-Match` matches gets a 304 without a body (`marlin.http.etags: false` turns it off).
  When the answer is a `@Cached` result, the ETag is the entry's version, so the 304 is sent
  without writing JSON; Redis entries have the same version on every instance. The TypeScript
  client's cache sends the ETag when it refreshes, and keeps its data on a 304.
- **Query cache, phase 2 (ADR 0043):** `marlin ts-client --vue`, `--svelte` and `--angular`
  write composables, stores and signals over the cache, beside `--react`; packages get each as
  its own entry. `createCache({ persist: { storage: localStorage } })` keeps the data across
  reloads (AsyncStorage and `indexedDbStorage()` work too), dropping it when the API changes or
  the user signs out. `dehydrate()` and `hydrate()` carry a server render's data to the browser.
  With `offline: "queue"`, changes made offline wait as `"paused"` and are sent in order when the
  network is back, surviving a reload with `persist`. `cache.mutation(call)` runs changes
  without a framework. A change started just before signing out is never sent for the next user.
- **Query cache in the TypeScript client (ADR 0043, phase 1):** `createCache()` keeps API data,
  shares requests, refreshes stale data in the background and on focus or reconnect, and pages
  through `Slice` routes. After a POST, PUT, PATCH or DELETE it refreshes the queries it affects:
  by path, by the new `@Reads` and `@Changes` tags on routes, or from the record a PUT or PATCH
  returns. Signing in and out clears it. `marlin ts-client --react` adds `useQuery`,
  `useSuspenseQuery`, `useInfiniteQuery` and `useMutation`. Teams on TanStack Query get
  `api.orders.findOne.options(args)` and `tanstack(queryClient)` for the same refreshing. Apps
  that don't import the cache don't bundle it.
- **Server-sent events (ADR 0064):** a route method that takes an `EventStream` keeps the response
  open and sends events as they happen: `stream.send("order.paid", order)`, with ids, retry hints
  and `lastEventId()` for clients that reconnect. Its other arguments are checked first, so a bad
  request is still a 400; the build refuses stream routes that aren't GET or return a value.
  `EventChannels.publish(channel, event)` reaches every subscribed stream on every instance,
  through Redis when the app has it. Heartbeats notice clients that left, a slow client's queue
  is bounded, and streams close (and new ones get 503) when the app stops. The TypeScript client
  subscribes with `api.orders.live(args, { onEvent })` over fetch, with the client's credentials,
  and reconnects with `Last-Event-ID`; `TestClient.events(path)` reads streams in tests. Both
  engines serve them.
- **JDK engine shutdown:** stopping no longer waits out the whole grace period when a client
  closes a keep-alive connection just as the app starts stopping.
- **MongoDB (marlin-mongo):** `@Document` records are the collection's schema: the build writes a
  codec and a `$jsonSchema` validator for each, without reflection. `@Repository` interfaces get
  generated implementations with derived finders (`findByEmail`), paging, typed filters, checked
  `@Query` and `@Aggregate` templates, `@Ref` references loaded in one batched query, audit and
  soft-delete fields, `@TenantId`, `@Version` and transactions on a replica set. `@Index`,
  `@Unique` and TTL indexes; a duplicate answers 409 naming the field. Numbered `@Migration`
  classes run before the app listens, then the validators and indexes are applied.
- **`@OnChange` listeners:** a provider method runs for each insert, update, replace or delete in
  a collection, read from MongoDB's change stream. Delivery is at least once, with retries; the
  position is saved so a restart resumes, and a lease runs each listener on one instance.
- **Kafka outbox on MongoDB:** `MongoOutbox` keeps events published in a `@Transactional` method
  in that MongoDB transaction until Kafka takes them. `marlin add kafka` writes it when the app has
  MongoDB and not Postgres.
- **Dev UI Documents section:** each `@Document`'s fields, indexes (built or not) and validator,
  each repository method's filter or pipeline, and a read-only document browser that's off until
  `marlin.dev.documents.enabled` is set, in dev only.
- **`marlin add mongo`** writes `MongoModule`, the `mongo.*` config, and a one-node replica set in
  `compose.yaml` and the dev Kubernetes overlay; tests start MongoDB in Docker.
  `marlin g mongo-migration <name>` writes the next migration.
- **`@Transactional(Mongo.class)`** names the store a class's transactions run on, needed when a
  module can see both a `Db` and a `Mongo`. The build asks for it and names both choices.
- **Tenants on two stores:** an app with marlin-data's `Tenants` and `MongoTenants` keeps `@Cached`
  entries and Kafka events per tenant across both (it used to refuse to start with two).
- **Contract-first scaffolding (ADR 0045):** `marlin contract prompt` and `lint`,
  `marlin scaffold --from <openapi>` (controllers, records with validation, access rules, CRUD
  resources and migrations, and `@ContractStub` service stubs that answer the contract's examples
  in dev), `marlin contract check --requested`, and `marlin contracts init` / `publish` for a
  shared contracts repository. `marlin ts-client --from <repo>#<service>` reads a published client.
- **Modules from library jars (ADR 0056, phase 1):** an app can import a module compiled in
  another jar, such as a shared library, and it wires, serves and keeps its access rules like the
  app's own. The processor embeds each imported library's metadata in the app's, so `marlin
  routes`, `marlin contract` and the TypeScript client list library routes too.
- **Marlin's port, 6275 (ADR 0062):** new apps listen on 6275 instead of the usually-taken 8080,
  workspace apps take 6276, 6277 and so on, and in dev a taken port of 6275-6299 moves to the
  next free one. Outside dev the port never moves. Existing apps keep their port.
- **Quieter dev logs:** the Dev UI asks only for the sections the app has, so modules that aren't
  installed no longer show 404s in the log, and its own requests log at DEBUG. The outbox relay
  shows the stack trace of the first failure when the database is unreachable, then one line a
  minute, and says when it reads again.
- **Workspaces (ADR 0056, phase 2):** `marlin new acme --workspace` starts one repository and one
  Gradle build, with apps in `apps/`, libraries in `libs/`, a version catalog and shared build
  logic. `marlin g app orders` adds an app on its own port. `marlin g library auth --into
  apps/orders` adds a library and makes the app import its module. Every command works in a
  project's folder or with `--project apps/orders`. From the root, `marlin dev` runs every app
  (or `--project apps/a,apps/b`), and `marlin build` and `marlin test` cover the whole workspace.
- **Global modules (ADR 0057):** `@Global` on a module makes its exports injectable in every
  module, with one import in the root module. Only the root (or another global module) may import
  it, it starts before the modules that use it, and a cycle through it fails the build. `marlin
  explain`, `marlin graph` and the Dev UI mark global modules.
- **Publishing libraries and images per app (ADR 0056, phase 3):** `marlin g library auth
  --publish` or `marlin add publish` makes a workspace library publishable to a Maven repository
  (`MARLIN_REPO_URL`, or `build/repo` to check), with sources and pinned versions; another
  repository then imports its modules as usual, and `marlin routes` lists their routes. Workspace
  apps get a Dockerfile, `marlin add docker` and `kubernetes` work in them, and `marlin add
  github-actions` or `gitlab-ci` at the root writes one pipeline that builds everything and pushes
  an image per app. Fixed: a library's metadata wasn't found in a published jar, only in a classes
  folder, so the CLI missed its routes outside a workspace.
- **Removing generated code (ADR 0058):** `marlin remove <kind> <name>` undoes `marlin g`.
  `marlin remove co OrdersController` deletes the class and its test and takes it out of its
  module. `marlin remove res customers` deletes the whole package and `AppModule`'s import of it.
  When other code still uses the class, it lists the lines and removes nothing unless `--force`.
  Migrations stay. It needs a clean git tree, and afterwards it checks the app still compiles. `c`
  is now a short form for controller in `marlin g`.
- **Signed in by default, if you choose (ADR 0034):** `@Authenticated` on the root module is the
  access rule for every route that has none of its own, instead of a build error. Only
  `@Authenticated` can be the default, only on the module nothing imports. `marlin new
  --auth-default` starts an app this way and `marlin g` then leaves the access line out. Routes on
  the default show "(app default)" in `marlin routes`, the metadata, `/openapi.json` and the Dev UI,
  and `marlin security diff` fails when a route that had its own rule falls back to it.
- **Locks and leaders for app code (ADR 0054):** a new module, marlin-locks. `locks.tryRun(name,
  lease, work)` runs work on one instance at a time, and `locks.acquire(name, lease, wait)` holds a
  lock, renewed in the background, with a fencing token that grows with every new holder.
  `LockUnavailable` answers 409. Locks are kept in Postgres, MongoDB, Redis or memory, and
  `marlin add locks` picks the store the app has. `@Leader("feature:name")` runs a provider method
  on one instance at a time, interrupted when the lock is lost or the app stops. With locks in the
  app, scheduled jobs never overlap across instances. The Dev UI has a **Locks** section.
- **Hashing and encryption for every app (ADR 0053):** `PasswordHasher` (Argon2id) moves from
  marlin-accounts to marlin-security, and a new `Encryptor` there encrypts any value with
  AES-256-GCM, bound to a name the caller gives, with key ids for rotation and a keyed hash for
  exact-match lookups. `@Encrypt` columns use it, and values they wrote before still decrypt. The
  keys move to `marlin.encryption`; `marlin.data.encryption` still works, and `marlin doctor`
  suggests the new name. marlin-data now depends on marlin-security. `@Encrypt` works on
  MongoDB `@Document` fields too, with the same keys: the generated codec encrypts and decrypts,
  `searchable = true` keeps a hash for exact-match finders, typed `eq` and indexes, the build
  refuses comparisons and queries that can't work on ciphertext, and
  `marlin g mongo-migration --encrypt collection.field` encrypts values already stored.
- **Response compression (ADR 0052):** `marlin.server.compression.enabled: true` gzips responses
  the client accepts gzip for, at least `min-size` (1KB) and of a listed type, on both engines,
  with `Vary: Accept-Encoding` and a weak ETag. Streams and answers that set a cookie are never
  compressed, and `@NoCompression` (or `ctx.noCompression()`) opts a route out. Off by default.
  `marlin.server.compression.requests: true` accepts gzipped request bodies, with `max-body-size`
  counting the unpacked bytes; marlin-client asks for gzip and unpacks it within `maxBody`; and
  `marlin doctor` warns when a proxy in the deployment files compresses too.
- **Your own exceptions' answers (ADR 0051):** `@ErrorStatus(value = 404, title = "Order not
  found")` on an exception class gives its status, so domain code needn't extend
  `HttpStatusException`; an `ErrorMapper<E>` provider shapes the problem when a status isn't enough
  (`ErrorAnswer.status(402).title(...).with("retryAfter", 30)`). Both answer over gRPC too, with
  the extra members as `google.rpc.ErrorInfo`. The build checks the statuses and the mappers.
  `@NotRetryable` (or `@ErrorStatus(retry = false)`) on an exception fails a queue job at once and
  sends a Kafka event to its dead-letter topic on the first attempt. Exceptions a controller
  method declares in `throws` show what they answer in OpenAPI, `marlin routes`, the Dev UI and
  the TypeScript client (`ApiError.is(e, errors.OrderNotFound)`), and `marlin contract check
  --requested` warns about a contract's 4xx that no declared exception gives.
- **Guards and interceptors on gRPC services (ADR 0050):** `@UseGuards`, `@UseInterceptors`,
  `@RateLimit` and `@QueryBudget` work on a `@GrpcService` class or rpc method (they used to fail
  the build). A guard's no answers `PERMISSION_DENIED`; an interceptor can replace a unary reply
  with another of the same type. `Invocation.type()` says HTTP or GRPC, and
  `invocation.details(GrpcContext.class)` gives the call. `app.useInterceptor(i, HTTP, GRPC)`
  names the kinds a global interceptor runs on; without kinds it stays routes only.
- **Interceptors on Kafka consumers (ADR 0050):** `@UseInterceptors` on a `@Consumer` method or its
  class, and `app.useInterceptor(i, EVENT)` for every consumer. They run inside the event's
  tenant; `invocation.payload()` is the event, so an interceptor can skip one by its content.
  `@UseGuards` on a consumer fails the build. The Dev UI lists an rpc's guards and interceptors,
  and a consumer's interceptors.
- **Hardened request path (ADR 0044):** both engines pass a hostile-input suite (malformed
  requests, smuggling, oversized lines and headers, slow clients). New `marlin.server.*` limits:
  `max-request-line` and `max-header-size` (8KB), `header-timeout` (20s), `read-timeout` (30s),
  `idle-timeout` (75s) and `max-connections` (8192), each refusal logged with the setting to raise.
  Paths are decoded once and strictly: a path parameter no longer turns `%252F` into a slash, and
  paths with encoded slashes, NULs, bad UTF-8 or `..` segments are refused with 400. Malformed
  chunks and query escapes are 400, not 500. Marlin's request parsers are fuzzed with Jazzer
  (`tests/fuzz`, `scripts/fuzz.sh`), on every build and nightly. An app on the JDK engine in `prod`
  logs a warning naming `marlin-server-helidon` (`marlin.server.jdk-in-production: true` silences it).
  The framework benchmark checks content types and checks again after load, and each report lists
  the headers every app adds. Dependabot and an OpenSSF Scorecard run on the repository.
- **CLI colours:** in a terminal, `marlin` prints in the docs' code colours (Dracula on dark,
  GitHub on light, chosen from the terminal's background or `marlin defaults set theme`), with
  ✓, ! and ✗ on each step. `--color auto|always|never` and `NO_COLOR` are respected; piped output
  and `--json` are unchanged. `marlin add` and `remove` keep AGENTS.md's module list current.
- **Docs:** Core and Architecture sections, and guides for MongoDB and API contracts.

## 0.1.0 (2027-01-01)

The first public release.

- **Core:** the NestJS style with modules and providers checked at build time (cycles included),
  validation, `async`/`await` on virtual threads, interceptors, `@Transactional`, `@Idempotent`,
  health endpoints and graceful shutdown.
- **Config:** profiles with `.env` (`marlin.config.env-files` chooses which), YAML imports
  (`optional:`, `classpath:`, `{profile}`), typed `@Config` records checked at startup and scoped to
  a module with `@Module(config = ...)`, `config.get(key, Type.class)` for one key, `Live` values
  reloaded while the app runs, secrets from files, age-encrypted files in git, Vault, AWS Secrets
  Manager and Google Secret Manager, credentials rotated without downtime, and
  `marlin config check --strict`. A list in a later file replaces the earlier list.
- **Servers:** Helidon and JDK engines.
- **Security:** deny-by-default access with roles, permissions and groups, JWT and OIDC, API keys,
  accounts with Argon2id and cookie sessions, second factors (TOTP, recovery codes, email and SMS
  codes, step-up), sign-in with OAuth2 providers, CORS, rate limits, security headers and audit
  events.
- **Data:** repositories generated at build time on Postgres, with queries checked against the
  schema, result shapes, tenancy, soft delete, audit columns, query budgets, encrypted columns,
  `@Stored` enum codes, `@Mask` in responses, and Flyway migrations. `@Index` and `@Unique` on
  `@Table` records are checked against the schema and drafted by `marlin g migration`; a duplicate
  in a unique index answers 409 naming the field. `@Via` loads many-to-many rows through a join
  table in one query.
- **Services:** HTTP clients by service name (config, Kubernetes DNS or Consul), Redis, `@Cached`,
  scheduled jobs with readable schedules (`@Every("2w")`, `on = {"MON", "THU"}`, `"last"`,
  `Repeat.QUARTERLY`, checked at build time), job queues, streamed downloads and `@Form` uploads,
  file storage, server-rendered pages with jte or Handlebars, email, Kafka events with an outbox,
  and gRPC services and clients from `.proto` files.
- **Dev UI:** routes, modules, config, queries, logs, queues and schedules (in words, with the next
  three runs). With marlin-data, a Data section lists each `@Table` record and each repository
  method with its SQL, and a SQL console runs read-only queries, Explain and Browse rows; with
  `marlin.dev.console.writes: true`, changes wait for Commit or Roll back. The console exists only
  in the `dev` profile and answers only requests from this machine.
- **TypeScript client:** `marlin ts-client` writes one file, a folder, or an npm package
  (`--package`), from the code or from a running app (`--from`). Each response carries the API's
  fingerprint in a `Marlin-Api` header, so a client generated for another version warns.
- **Tools:** OpenAPI, AsyncAPI and Swagger UI, a production ops view, `@MarlinTest`, the `marlin`
  CLI and its MCP server (with `marlin contract check`, `marlin services`, `marlin g test` and
  `marlin package`), `marlin add` and `marlin remove` for several capabilities at once (`remove`
  deletes the files `add` created that you haven't edited), `marlin-ai`, and Docker, Kubernetes
  and CI files.
