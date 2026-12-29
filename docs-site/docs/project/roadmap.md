---
title: Roadmap
---

# Roadmap

Black Marlin is at **0.1**. The API can still change before 1.0. After 1.0, there are no breaking
changes within a major version.

## Built

- **Core:** the NestJS style, modules and providers checked at build time, validation,
  `async`/`await` on virtual threads, interceptors, `@Transactional`, `@Idempotent`.
- **Servers:** Helidon and JDK engines, native images with GraalVM (`marlin add native`), and the
  AOT cache in the Dockerfile for faster starts on the JVM.
- **Operations:** config profiles with `.env`, text or JSON logs, health endpoints, graceful
  shutdown, metrics for requests, the JVM, pools, queues, caches and calls, a production ops view
  of one instance, profiles with Java Flight Recorder, pinned virtual threads and thread dumps,
  Prometheus and OpenTelemetry export.
- **Security:** deny-by-default access, JWT and OIDC, API keys, accounts with Argon2id and cookie
  sessions, second factors (authenticator apps, recovery codes, email and SMS codes) with step-up
  for sensitive routes, one-time codes, sign-in with Google, Microsoft, GitLab, GitHub or any
  OIDC provider, OAuth2 tokens for calls between services, CORS, rate limits, security headers, values masked in
  responses.
- **Data:** the compile-time data layer on Postgres (repositories, query checks against the
  schema, result shapes with many-to-many, `@Index` and `@Unique` checked against the schema,
  tenancy, soft delete, audit columns, query budgets, encrypted columns with key rotation) and
  Flyway migrations.
- **Services:** generated HTTP clients, Redis, `@Cached` method results (in memory or Redis,
  evicted after commit on every instance), scheduled jobs (cron, or readable schedules such as every three months on the last day at
  18:00, checked at build time), background job queues, streamed
  downloads and `@Form` uploads, file storage, server-rendered pages with jte or Handlebars,
  email, Kafka events (typed `@Event` records, `@Consumer` methods checked at build time, retries,
  dead-letter topics, an outbox in Postgres for events published inside transactions, an AsyncAPI
  document, `marlin topics`, and event checks in `marlin contract check`), gRPC services from
  `.proto` files (checked at build time, with the same access rules as routes, on the Helidon
  engine's port, with the health service, reflection in dev, the Dev UI and `.proto` checks in
  `marlin contract check`) and gRPC clients by service name with deadlines that carry on, and service names (clients that call a service by name, resolved by config,
  Kubernetes DNS or Consul, with `marlin contract check` and `marlin services`), server-sent
  events, and WebSockets on the Helidon engine (rooms across instances, tickets, origin checks
  and limits).
- **Config:** typed `@Config` records checked at build time and optionally scoped to a module,
  the `.env` and YAML files chosen in config, `Live` values reloaded while the
  app runs (checked as a whole, with history and rollback), secrets from mounted files, age-encrypted
  files in git, Vault, AWS Secrets Manager and Google Secret Manager, credentials rotated without
  downtime, and `marlin config check --strict` before a deploy.
- **Tools:** OpenAPI and Swagger UI, the Dev UI (with request, entity and repository, SQL console, log, cache, queue, Kafka and health views), `@MarlinTest`, the `marlin` CLI (also as an MCP
  server for AI coding agents), `marlin-ai`, Docker, Kubernetes and CI files, and
  `marlin ts-client`, a typed TypeScript client for frontends (one file, read from a running
  app, or an npm package), with sign-in by tokens or a session cookie, second factors and step-up.

## Next

Before the launch on 1 January 2027, in this order, one at a time:

1. Hardening the request path (ADR 0044). Done: a suite of hostile requests both engines pass
   (malformed requests, request smuggling, oversized and slow requests, paths that pass for
   others), the server's limits as [settings](../fundamentals/servers.md#limits), fuzzing of the parsers
   Marlin has above the socket in CI and nightly, a warning for the JDK engine in `prod`,
   benchmarks that check answers and show each app's work per request, weekly dependency updates
   and an OpenSSF Scorecard. An independent review of the request path comes before 1.0.
2. Guards and interceptors on gRPC services and Kafka consumers (ADR 0050), and your own
   exceptions mapped once for HTTP, gRPC, events and jobs (ADR 0051). ADR 0050 is done:
   `@UseGuards`, `@UseInterceptors`, `@RateLimit` and `@QueryBudget` work on gRPC services,
   `@UseInterceptors` on Kafka consumers, and global interceptors name the kinds of call they run
   on. ADR 0051 is done: `@ErrorStatus` and `ErrorMapper` give your own exceptions their
   answers over HTTP and gRPC, `@NotRetryable` fails a job or dead-letters an event at once, and
   the statuses a route declares show in OpenAPI, `marlin routes`, the Dev UI and the TypeScript
   client.
3. Response compression, off by default (ADR 0052), is done:
   `marlin.server.compression.enabled` gzips responses on both engines, never for streams or
   answers that set a cookie, and `@NoCompression` opts a route out. Gzipped request bodies are
   accepted when allowed, counted unpacked against the body limit, and marlin-client asks for and
   unpacks gzip.
4. Password hashing and encryption for every app, and encrypted MongoDB fields (ADR 0053), is
   done: `PasswordHasher` and `Encryptor` are in marlin-security, with the keys under
   `marlin.encryption`, and `@Encrypt` works on Postgres columns and MongoDB fields alike.
5. Locks and leader election for app code (ADR 0054) is done: marlin-locks, with
   `locks.tryRun`, `locks.acquire`, fencing tokens and `marlin add locks` on Postgres, MongoDB,
   Redis or memory; `@Leader` methods; scheduled jobs that don't overlap across instances; and a
   Locks section in the Dev UI.
6. The app-wide access default (ADR 0034) is done: `@Authenticated` on the root module is the rule
   for routes without their own, `marlin new --auth-default` starts an app that way, and every
   access listing marks those routes "(app default)".
7. Removing generated code (ADR 0058) is done: `marlin remove res orders`, `marlin remove co
   OrdersController` and the other generator kinds, refused while other code uses the class.
8. Workspaces and libraries (ADR 0056) are done: modules from library jars wire and serve like
   the app's own; `marlin new --workspace`, `marlin g app` and `marlin g library` build several
   apps and their libraries as one Gradle build; libraries publish to a Maven repository with
   `marlin add publish`; and each app ships as its own image from one workspace pipeline.
9. `@Global` modules (ADR 0057) are done: a module whose exports every module can inject,
   imported once by the root module, and marked as global in `marlin explain` and the Dev UI.
10. Server-sent events (ADR 0064) are done: a route method that takes an `EventStream` sends
    events as they happen, `EventChannels` publishes to subscribed streams on every instance, and
    the TypeScript client subscribes and reconnects with `Last-Event-ID`.
11. The TypeScript client's query cache (ADR 0043) is done: `createCache()`, refreshing by path
    and by `@Reads`/`@Changes` tags, TanStack options, React, Vue, Svelte and Angular bindings,
    persistence, server-side rendering, offline changes, ETags with 304s (tied to `@Cached`), and
    live refreshing when anyone changes the data (`live: true`, over server-sent events).
12. Devices and network (ADR 0059, phase 1). `marlin add devices` and `marlin add network` are
    done: device lists, remote sign-out, new-device emails or step-up, trusted devices, the ISP,
    country and Tor for each caller, sightings per account and address, `DeviceContext` and
    `NetworkContext` for business logic, the TypeScript client sending the device's key and
    details, and Devices and Networks sections in the Dev UI. Locations and risk checks follow
    after launch.
13. The first batteries (ADR 0060): signed webhooks out and verified webhooks in (`marlin add
    webhooks` and `@VerifyWebhook`, done), feature flags (`marlin add flags` and `@Flag`, done), and
    `marlin seed` with `marlin g seed` (done).
14. The performance programme (ADR 0046): measurement first, then the hot path, startup and the
    data path.
15. Audit logs on data (ADR 0061): `marlin add audit` and `@Audited`, with each change recorded
    in the same statement and `AuditLog` to read it (done). Failed attempts, retention, the Dev
    UI view, tamper evidence and MongoDB follow after launch.

After the launch: the rest of audit logs (ADR 0061), locations and risk checks (ADR 0059), then
the next batteries (ADR 0060) with Firebase sign-in, App Check and push (`marlin add firebase`,
ADR 0063), MySQL and Oracle (ADR 0048) and durable workflows (ADR 0055).

## Later

- Postgres beyond plain columns in marlin-data (ADR 0041 lists the order): projections,
  aggregates, conditions on related rows and Postgres operators (arrays, jsonb, `ilike`,
  full-text search) in `select()`; pgvector columns with nearest-neighbour queries; PostGIS
  points with distance queries; typed calls to stored functions and procedures; composite
  primary keys. Until then, a full-SQL `@Query` covers them and is checked against Postgres.
- An AI assistant in the CLI, with your own model key: `marlin ai login anthropic|openai|gemini`
  keeps the key in the system keychain (never in a file), `marlin ask` answers questions about
  the project from its metadata, ADRs and docs, and `marlin fix` runs the build and proposes a
  diff for its errors, which you review before it's applied. Model names stay configuration.
  Meanwhile `marlin mcp` and the generated `AGENTS.md` give Claude Code, Codex, Gemini CLI and
  others the same knowledge.
- More of `marlin-gateway` ([API gateway](../microservices/gateway.md) has routes, access
  checks and streaming): routes written from the workspace's apps, retries, a circuit breaker,
  rate limits, a backend-for-frontend, and SSE, gRPC and WebSocket traffic.
- A system of services from one command. `marlin new fintech-backend --workspace --apps
  user-service,payment-service` already writes the apps side by side, each in its own layout
  (`marlin g app <name> --arch`), runs them together with service discovery, and builds an image
  for each from one pipeline (ADR 0056); `marlin add gateway --project edge` makes one app the
  gateway. Then `marlin link payment-service --calls identity-service --via grpc`, or
  `--publishes` and `--consumes` for Kafka, adds the client, the server side and the contract
  check for one link.
- CORS per controller or method: `@Cors("partners")` uses a named policy from
  `marlin.cors.policies.partners.*` in place of the app-wide one, preflight requests included.
  Origins stay in configuration, since they differ between environments.
- Encrypted payloads on top of TLS, for apps whose traffic passes through TLS-ending proxies or
  whose auditors ask for it: `@Encrypted` routes (or the whole app) take and answer JWE with a
  key per message, server keys published and rotated, messages bound to the session and device,
  and replays refused. The TypeScript client handles it; mobile apps use standard JOSE libraries.
- The Kafka outbox relay, MongoDB migrations and change stream listeners on `Locks` (ADR 0054):
  they keep their own locks or leases until they're next changed.
- Tracing across services: W3C trace context with trace and span IDs, exported over OpenTelemetry,
  through HTTP, gRPC, Kafka events and queue jobs. Request IDs (`X-Request-Id`) already reach the
  logs, the audit events and outgoing HTTP calls; they'd also travel with gRPC calls, events and
  jobs.
- Circuit breakers for HTTP and gRPC clients, beside the instance ejection they do now.
- Contract-first scaffolding and shared API contracts (ADR 0045, in progress): `marlin contract
  prompt` and `lint`, `marlin scaffold --from`, `marlin contract check --requested`, and
  `marlin contracts init` / `publish` are available. Scaffolding creates controllers, records,
  access rules, CRUD data resources and migrations; unfinished service stubs can return supplied
  examples in dev. A shared Git repository can hold requested contracts and published clients.
  OpenAPI error responses are not generated into controller behavior yet. See the [API contracts
  guide](../apis/openapi.md) for current behavior and limits.
- In the TypeScript client, `api.status`: the backend's health, checked ahead of calls, so a
  frontend can tell users the backend is down before a request fails.
- MongoDB in its own module, `marlin-mongo` (ADR 0047, M1–M3 built): generated document codecs and
  validators, repositories, typed filters and checked query templates, batched references, audit
  and soft-delete fields, tenancy, optimistic locking, replica-set transactions, startup
  migrations, the Dev UI's Documents section with a read-only browser, `@OnChange` listeners on
  change streams, and the Kafka outbox in MongoDB.
- MySQL and Oracle beside Postgres (ADR 0048, proposed): one relational database per app,
  chosen with `marlin new --db postgres|mysql|oracle` or `marlin add`, behind the same data API,
  with SQL, schema snapshots and build-time checks for each. An app has one database of each
  kind (relational, MongoDB, Redis and so on); several relational databases and read replicas
  are deferred.
- The Express style: `app.get(...)` routes in one file, on the same core.
- Agent tools generated from annotations.
- WebSockets: the TypeScript client, `marlin-metadata.json`, the Dev UI, the gateway and a Java
  client (ADR 0069 phases 2 and 3).
- Live reload inside the JVM, and Dev Services (databases started for `marlin dev`).
- Email: transports for providers' HTTP APIs, CSS inlining, and template previews with sample
  data.
- Queues: flows, per-queue rate limits, progress events and pausing.
- Passkeys.
- Sign in with Apple, and OAuth2 token exchange (RFC 8693) and introspection (RFC 7662).
- Moving a NestJS project to Marlin: `marlin migrate .` reads the NestJS project at the given
  folder and writes a Marlin project with the same modules, controllers, providers, DTOs with
  their validation, and guards, then lists what it couldn't carry over. `--dir` names the folder
  to write, and `--name` gives the project another name (by default it keeps the NestJS
  project's name).

## Known limitations

- Postgres is the only relational database the data layer supports; MongoDB has its own module.
- Queued jobs reach other instances by polling, once a second by default.
- Multipart forms need the CSRF token in the `X-CSRF-Token` header, not a form field.
- gRPC: the message size limit is checked after Helidon has read the message, so it doesn't
  bound the server's memory. Set a limit at the ingress or the mesh as well.
- There are no published performance numbers yet. The benchmarks in the repository run on a
  laptop, and claims wait until they run on dedicated hardware with the method published.

## Phases

Phases open when the previous gate is met, not on dates.

```mermaid
flowchart TD
  P0["Phase 0 · Spike"] -->|"engine chosen; generated wiring compiles and debugs cleanly"| P1
  P1["Phase 1 · Core: NestJS-style modules, DI, config, routing, build-time checks"] -->|"example app runs end to end"| P2
  P2["Phase 2 · Developer experience: Express style, CLI v1, JDBC, JWT, tests, OpenAPI, agents, native"] -->|"new developer reaches a CRUD endpoint in 10 minutes"| P3
  P3["Phase 3 · Public beta"] -->|"3 outside teams in production; 2 maintainers"| P4
  P4["Phase 4 · 1.0"]
```

## Not planned

A reactive API in the core, a runtime ORM with sessions, proxies and lazy loading, a home-grown
HTTP parser or crypto, Rust inside the runtime before 1.0, industry blueprints, and performance
claims that aren't backed by published benchmarks.

The full vision is in `docs/01-vision.md` in the repository.
