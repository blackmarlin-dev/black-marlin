# Changelog

All notable changes to Black Marlin are recorded here. Versions follow
[semantic versioning](https://semver.org); before 1.0, a minor version can change the API.

## Unreleased

- **`marlin remove` undoes `marlin add`:** it deletes the files `add` created that you haven't
  edited, takes their modules out of `AppModule`, refreshes `compose.yaml` and `k8s/` files you
  haven't edited, and lists by file and line the code that still uses the capability. Edited files,
  files other code uses, and migrations are kept. `marlin add` records the files it creates in
  `.marlin/generated.json` (commit it); apps without one are compared with what `add` writes now.
- **`marlin add` and `remove` take several capabilities:** `marlin add redis queue cache`, or with
  commas. All names are checked before anything changes, and a failure part-way names what was
  added and the command that finishes the rest.
- **Building before 0.1.0 is on Maven Central:** `marlin new` now says to add `mavenLocal()` (or to
  create apps with `MARLIN_MAVEN_LOCAL=1`), and a failed `marlin build` says so when the app's
  Black Marlin version is in Maven Local but the app only reads Maven Central.
- **Dev UI Data section:** with marlin-data, the Dev UI lists each `@Table` record (columns, SQL
  types, markers, foreign keys, and indexes, marking undeclared ones) and each repository method with
  the SQL it runs. It reads build output only: the processor writes
  `META-INF/marlin/marlin-data.json`. Switched by `marlin.dev.data.enabled`. `marlin new` (and
  `marlin add dev-ui` / `openapi`) now writes the Dev UI and Swagger switches into
  `application-dev.yml`.
- **Dev UI SQL console:** the Data section's Console tab runs SQL against the app's database in a
  read-only transaction, on a connection of its own, with a timeout and a row cap. It has Explain,
  Browse rows, and Open in console from the query timeline and repositories. It's only in the
  `dev` profile (the app refuses to start with `marlin.dev.console.enabled: true` elsewhere), and
  answers only requests from this machine.
  With `marlin.dev.console.writes: true`, changes wait in an open transaction for Commit or Roll
  back (rolled back after 2 minutes), and a Tenant field fills in `@TenantId` for Browse and
  repository statements.
- **Scheduler:** readable schedules. `@Every` takes weeks, months and years (`2w`, `3mo`, `1y`, or
  words such as `"3 months"`), `on` for weekdays, days of the month (`last`, `first MON`) and dates
  (`MAR 15`), several `at` times and a `from` date, all checked at build time. `Repeat` constants
  name the common ones (`Repeat.QUARTERLY`). The Dev UI describes each schedule in words and
  shows its next three runs. `1M` is refused as ambiguous: write `1m` or `1mo`.
- **Config:** `@Module(config = PaymentsConfig.class)` scopes a `@Config` record to a module
  (shared through `exports`), checked at build time. `marlin.config.env-files` chooses the `.env`
  files (`[]` for none), `marlin.config.import` adds YAML files (`optional:`, `classpath:`,
  `{profile}`), and `config.get(key, Type.class)` reads one key with the records' conversions.
  The guide has a "Coming from NestJS" table.
- **TypeScript client:** `marlin ts-client --out src/api.ts` writes one file; a folder still
  gets the separate files. `--from https://staging.example.com` (or a contract file) writes it
  from a running app's `/_marlin/client.json`, on in dev and token-protected elsewhere, so
  frontend developers don't need the backend's code. `--package @acme/orders-api --out
  build/client` writes an npm package (`index.js`, `index.d.ts`, `package.json` with the app's
  version) for CI to `npm publish`. Each response carries the API's fingerprint in a
  `Marlin-Api` header (exposed by CORS); a client generated for another version warns once,
  or calls `onStaleApi`.
- **Indexes and unique values in marlin-data:** `@Index` (several columns, order, partial,
  GIN/GiST/BRIN/hash) and `@Unique` on `@Table` records, checked against `db/schema.json` and
  drafted by `marlin g migration`; `--list-undeclared` lists the rest. A duplicate in a declared
  unique index answers 409 naming the field (`errors: [{field: "email", message: "is already
  taken"}]`). Run `marlin db sync` again so the snapshot records indexes.
- **Many-to-many:** `@Via(table = "order_tags")` loads related rows through a join table, in one
  query, without an entity for it.
- **Changed:** a list in a later config file (a profile file, `./config/` or an import) replaces
  the earlier list instead of merging item by item, and `[]` clears it.

## 0.1.0 (2026-12-20)

The first public release.

- **Core:** the NestJS style with modules and providers checked at build time (cycles included),
  validation, `async`/`await` on virtual threads, interceptors, `@Transactional`, `@Idempotent`,
  health endpoints and graceful shutdown.
- **Config:** profiles with `.env`, typed `@Config` records checked at startup, `Live` values
  reloaded while the app runs, secrets from files, age-encrypted files in git, Vault, AWS Secrets
  Manager and Google Secret Manager, credentials rotated without downtime, and
  `marlin config check --strict`.
- **Servers:** Helidon and JDK engines.
- **Security:** deny-by-default access with roles, permissions and groups, JWT and OIDC, API keys,
  accounts with Argon2id and cookie sessions, second factors (TOTP, recovery codes, email and SMS
  codes, step-up), sign-in with OAuth2 providers, CORS, rate limits, security headers and audit
  events.
- **Data:** repositories generated at build time on Postgres, with queries checked against the
  schema, result shapes, tenancy, soft delete, audit columns, query budgets, encrypted columns,
  `@Stored` enum codes, `@Mask` in responses, and Flyway migrations.
- **Services:** HTTP clients by service name (config, Kubernetes DNS or Consul), Redis, `@Cached`,
  scheduled jobs, job queues, streamed downloads and `@Form` uploads, file storage,
  server-rendered pages with jte or Handlebars, email, Kafka events with an outbox, and gRPC
  services and clients from `.proto` files.
- **Tools:** OpenAPI, AsyncAPI and Swagger UI, the Dev UI and a production ops view, `@MarlinTest`,
  the `marlin` CLI and its MCP server (with `marlin contract check`, `marlin services`,
  `marlin g test` and `marlin package`), `marlin ts-client` for TypeScript frontends,
  `marlin-ai`, and Docker, Kubernetes and CI files.
