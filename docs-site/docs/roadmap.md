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
  shutdown.
- **Security:** deny-by-default access, JWT and OIDC, API keys, accounts with Argon2id and cookie
  sessions, CORS, rate limits, security headers.
- **Data:** the compile-time data layer on Postgres (repositories, query checks against the
  schema, result shapes, tenancy, soft delete, audit columns, query budgets) and Flyway
  migrations.
- **Services:** generated HTTP clients, Redis, scheduled jobs, background job queues, streamed
  downloads and `@Form` uploads, file storage, server-rendered pages with jte or Handlebars, and
  email.
- **Tools:** OpenAPI and Swagger UI, the Dev UI, `@MarlinTest`, the `marlin` CLI (also as an MCP
  server for AI coding agents), `marlin-ai`, and Docker, Kubernetes and CI files.

## Next

The order may change. Each item gets an architecture decision record before it's built.

| Feature | What it adds |
| --- | --- |
| Live config and secrets | Typed config records known at build time; settings that change while the app runs and settings that need a restart, declared in code; changes checked as a whole and rolled back if invalid; secrets from files, Vault or cloud secret managers, rotated without downtime; encrypted values in git; `marlin config check` before a deploy |
| `@Encrypt` and `@Mask` | Columns encrypted in the database, with exact-match search where asked for and key rotation; values masked in responses, logs, audit events and the Dev UI, and shown to callers with a permission |
| MFA and one-time codes | TOTP with recovery codes, codes by email and SMS, step-up sign-in for sensitive routes, a general one-time code API |
| OAuth2 | Sign-in with external providers, and tokens for calls between services |
| `@Cached` | Method results cached in memory or Redis, from generated code, with invalidation shared by every instance |
| Ops view | A production view of memory, CPU, threads, request latency, pools and queues; on-demand CPU profiles with Java Flight Recorder; pinned virtual threads; Prometheus and OpenTelemetry export |
| Service names | Clients that call services by name, resolved by config, Kubernetes DNS or Consul; `marlin contract check` to catch a breaking change between services at build time |

## Later

- Kafka, with an outbox that shares the queue's table.
- MySQL, behind the same data API.
- The Express style: `app.get(...)` routes in one file, on the same core.
- Agent tools generated from annotations.
- Server-sent events, WebSockets, HTTP/2 and gRPC on the Helidon engine.
- Live reload inside the JVM, and Dev Services (databases started for `marlin dev`).
- Native images with GraalVM.
- Email: transports for providers' HTTP APIs, CSS inlining, and template previews with sample
  data.
- Queues: flows, per-queue rate limits, progress events and pausing.
- Passkeys.

## Known limitations

- Postgres is the only database the data layer supports.
- Queued jobs reach other instances by polling, once a second by default.
- Multipart forms need the CSRF token in the `X-CSRF-Token` header, not a form field.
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
