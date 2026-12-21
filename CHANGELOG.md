# Changelog

All notable changes to Black Marlin are recorded here. Versions follow
[semantic versioning](https://semver.org); before 1.0, a minor version can change the API.

## Unreleased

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
