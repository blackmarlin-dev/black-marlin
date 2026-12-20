---
title: Roadmap
---

# Roadmap

Black Marlin is at **0.1**. The API can still change before 1.0. After 1.0, there are no breaking
changes within a major version.

## Built

- **Core:** the NestJS style, modules and providers checked at build time, validation,
  `async`/`await` on virtual threads, interceptors, `@Transactional`, `@Idempotent`.
- **Servers:** Helidon and JDK engines.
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
  schema, result shapes, tenancy, soft delete, audit columns, query budgets, encrypted columns
  with key rotation) and Flyway migrations.
- **Services:** generated HTTP clients, Redis, `@Cached` method results (in memory or Redis,
  evicted after commit on every instance), scheduled jobs, background job queues, streamed
  downloads and `@Form` uploads, file storage, server-rendered pages with jte or Handlebars,
  email, Kafka events (typed `@Event` records, `@Consumer` methods checked at build time, retries,
  dead-letter topics, an outbox in Postgres for events published inside transactions, an AsyncAPI
  document, `marlin topics`, and event checks in `marlin contract check`), gRPC services from
  `.proto` files (checked at build time, with the same access rules as routes, on the Helidon
  engine's port) and gRPC clients by service name with deadlines that carry on, and service names (clients that call a service by name, resolved by config,
  Kubernetes DNS or Consul, with `marlin contract check` and `marlin services`).
- **Config:** typed `@Config` records checked at build time, `Live` values reloaded while the
  app runs (checked as a whole, with history and rollback), secrets from mounted files, age-encrypted
  files in git, Vault, AWS Secrets Manager and Google Secret Manager, credentials rotated without
  downtime, and `marlin config check --strict` before a deploy.
- **Tools:** OpenAPI and Swagger UI, the Dev UI (with request, log, cache, queue, Kafka and health views), `@MarlinTest`, the `marlin` CLI (also as an MCP
  server for AI coding agents), `marlin-ai`, Docker, Kubernetes and CI files, and
  `marlin ts-client`, a typed TypeScript client for frontends, with sign-in by tokens or a
  session cookie, second factors and step-up.

## Next

- **More [gRPC](guides/grpc.md):** the health and reflection services, the Dev UI, and `.proto`
  checks in `marlin contract check`.
- **Readable schedules** for the [scheduler](guides/scheduler.md): intervals such as every three
  months on a given day and time, and a `Repeat` enum for common ones, checked at build time and
  turned into the cron expressions the scheduler already runs.

## Later

- `marlin-gateway`: a gateway on the same core that routes HTTP/1.1, HTTP/2 and gRPC traffic to
  services by name.
- In the TypeScript client, `api.status`: the backend's health, checked ahead of calls, so a
  frontend can tell users the backend is down before a request fails.
- MySQL, behind the same data API.
- The Express style: `app.get(...)` routes in one file, on the same core.
- Agent tools generated from annotations.
- Server-sent events and WebSockets on the Helidon engine.
- Live reload inside the JVM, and Dev Services (databases started for `marlin dev`).
- Native images with GraalVM.
- Email: transports for providers' HTTP APIs, CSS inlining, and template previews with sample
  data.
- Queues: flows, per-queue rate limits, progress events and pausing.
- Passkeys.
- Sign in with Apple, and OAuth2 token exchange (RFC 8693) and introspection (RFC 7662).
- An app-wide access default (ADR 0034, proposed): `@Authenticated` on the root module covers
  routes that declare no rule, so controllers only state `@Public`, `@Roles` or `@Permission`
  where they differ. Opt-in, and shown as "(app default)" wherever access is listed.
- Moving a NestJS project to Marlin: `marlin migrate .` reads the NestJS project at the given
  folder and writes a Marlin project with the same modules, controllers, providers, DTOs with
  their validation, and guards, then lists what it couldn't carry over. `--dir` names the folder
  to write, and `--name` gives the project another name (by default it keeps the NestJS
  project's name).

## Known limitations

- Postgres is the only database the data layer supports.
- Queued jobs reach other instances by polling, once a second by default.
- Multipart forms need the CSRF token in the `X-CSRF-Token` header, not a form field.
- gRPC: a method the app doesn't serve answers `NOT_FOUND` rather than `UNIMPLEMENTED`, and
  messages have no size limit of Marlin's own yet.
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
