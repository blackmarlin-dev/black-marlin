# Changelog

All notable changes to Black Marlin are recorded here. Versions follow
[semantic versioning](https://semver.org); before 1.0, a minor version can change the API.

## 0.1.0 (unreleased)

The first public release.

- **Core:** the NestJS style with modules and providers checked at build time, validation,
  `async`/`await` on virtual threads, interceptors, `@Transactional`, `@Idempotent`, config
  profiles with `.env`, health endpoints and graceful shutdown.
- **Servers:** Helidon and JDK engines.
- **Security:** deny-by-default access, JWT and OIDC, API keys, accounts with Argon2id and cookie
  sessions, CORS, rate limits and security headers.
- **Data:** repositories generated at build time on Postgres, with queries checked against the
  schema, tenancy, soft delete, audit columns, query budgets and Flyway migrations.
- **Services:** HTTP clients, Redis, scheduled jobs, job queues, streamed downloads and `@Form`
  uploads, file storage, server-rendered pages with jte or Handlebars, and email.
- **Tools:** OpenAPI and Swagger UI, the Dev UI, `@MarlinTest`, the `marlin` CLI and its MCP
  server, `marlin-ai`, and Docker, Kubernetes and CI files.
