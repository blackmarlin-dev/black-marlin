# Architecture decision records

Short records of decisions and why they were made. Add one per decision: copy the format of
0001, number it, and keep it to one screen.

| ADR | Decision | Status |
| --- | --- | --- |
| [0001](0001-nestjs-style-first.md) | NestJS-style modules first; Express style next; more styles through a Style SPI | Accepted |
| [0002](0002-readable-compile-time-wiring.md) | Wiring is generated at compile time as readable Java | Accepted |
| [0003](0003-rust-for-tooling-only.md) | Rust for the CLI and tooling; the runtime is pure Java | Accepted |
| [0004](0004-jdk-engine-for-the-skeleton.md) | The skeleton runs on the JDK HTTP server until the engine spike | Accepted |
| [0005](0005-java-25-final-features-only.md) | Java 25 baseline, final features only | Accepted |
| [0006](0006-agentic-in-two-directions.md) | Agentic in two directions: agents in apps, agents driving the framework | Accepted |
| [0007](0007-jackson-3-and-snakeyaml-engine.md) | Jackson 3 for JSON and SnakeYAML Engine for config, behind Marlin's own APIs | Accepted |
| [0008](0008-slf4j-api-with-marlins-own-console.md) | SLF4J as the logging API, rendered by Marlin's own console backend; core stays on System.Logger | Accepted |
| [0009](0009-transactional-through-generated-subclasses.md) | @Transactional through generated subclasses; inject an interface from its one provider | Accepted |
| [0010](0010-project-layouts-chosen-at-creation.md) | Project layouts (layer, feature, hexagonal, modular) chosen with `marlin new --arch`; generators follow them | Accepted |
| [0011](0011-operations-basics.md) | Flyway in its own module, three health endpoints, readiness-first graceful shutdown, text or JSON logs chosen by the team | Accepted |
| [0012](0012-testing-kit.md) | Testing kit: @MarlinTest, slices, overrides through generated `provide` calls, test resources such as Postgres in Docker | Accepted |
| [0013](0013-two-engines-and-protocols-on-helidon.md) | Helidon engine for production, JDK engine kept; Marlin builds protocol APIs, Helidon serves the protocols; own stack deferred | Accepted, engines built |
| [0014](0014-compile-time-data-layer.md) | Data layer generated at build time and checked against a schema snapshot; result shapes decide what loads; no sessions, proxies or lazy loading | Accepted |
| [0015](0015-security-deny-by-default.md) | Security: deny by default, @Roles/@Permission lists (any by default, `match = ALL`), role and permission groups, access map and diff, access from token, database or custom source, Argon2id accounts | Accepted, S1–S4 built |
| [0016](0016-redis-stores-then-kafka-with-outbox.md) | Redis as the shared store for idempotency, rate limits, access caches and sessions, before S6; caching via generated `@Cached`; Kafka with an outbox after the data layer | Accepted |
| [0017](0017-deployment-files-from-capabilities.md) | Dockerfile, compose, Kustomize and CI pipelines generated from the app's services; reruns keep edited files | Accepted, built |
| [0018](0018-http-client-generated-on-java-net-http.md) | HTTP client: `@HttpClient` interfaces generated at build time and a fluent `Http` on java.net.http; typed failures answer 502/504; safe calls retried; calls in the Dev UI timeline; `StubServer` for tests | Accepted, built |
| [0019](0019-scheduler-from-annotations-with-optional-locks.md) | Scheduler: `@Cron` and `@Every` checked at build time and registered in generated wiring; stacked annotations run one job at each schedule; `@Every(at = ...)` for a time of day; optional Redis or Postgres lock per run; Jobs in the Dev UI | Accepted, built |
| [0020](0020-queue-with-postgres-redis-and-memory-stores.md) | Queue: `@Worker` methods registered at build time; typed `Queue<T>` with id, delay, priority, attempts and backoff; Postgres (`SKIP LOCKED`, joins the transaction), Redis (Lua) or memory stores; `Transactions.afterCommit`; Queues in the Dev UI | Accepted, built |
| [0021](0021-files-streamed-bodies-uploads-and-storage.md) | Files: streamed request and response bodies with a 413 limit (`marlin.server.max-body-size`); `Download` with Range, If-Range and 304s; then `@Form` records for forms and multipart uploads and `marlin-storage` (local, S3 with SigV4, presigned URLs) | Accepted, built |
| [0022](0022-templates-jte-and-handlebars-behind-view.md) | Templates: `View` and `ViewRenderer` in core; marlin-template with jte (compiled at build time, default) or Handlebars; dev reload; CSRF tokens for HTML forms | Accepted, built |
| [0023](0023-mail-rendered-now-sent-by-smtp-or-the-queue.md) | Mail: `Email` rendered to a `MailMessage` when written; sent over SMTP (Angus Mail) now or from the `mail` queue with retries; 5xx refusals fail at once (`PermanentFailure`); memory transport in dev and tests, previewed in the Dev UI | Accepted, built |
| [0024](0024-typed-config-live-values-and-secrets.md) | Config: `@Config` records read by generated code, with defaults, validation and unknown-key errors; then `Live<T>` values reloaded all or nothing, a `Secret` type with file and age-encrypted sources, rotation without downtime, and external secret stores | Accepted, C1–C5 built |
| [0025](0025-encrypted-columns-and-masked-values.md) | Data protection: `@Encrypt` components stored as AES-256-GCM `bytea` with the key id in each value, keys from config, rotation and re-encryption, exact-match search through a blind index; `@Mask` on values in responses, shown in full to callers with a permission | Accepted, built |
| [0026](0026-second-factors-and-one-time-codes.md) | Second factors: `OneTimeCodes` for any purpose; TOTP with recovery codes and email/SMS codes through a `CodeSender` in marlin-accounts, with TOTP secrets encrypted; sign-in returns a challenge when a second factor is due; `@SecondFactor(within)` step-up with RFC 9470 401s | Accepted, built |
| [0027](0027-oauth2-sign-in-and-service-tokens.md) | OAuth2: sign-in with Google, Microsoft, GitLab, GitHub or any OIDC provider in marlin-oauth2 (PKCE, state and nonce in an encrypted cookie, never linking by email alone, a one-time code for apps on another origin); client credentials tokens for `marlin.clients.<name>.oauth2` | Accepted, built |
| [0028](0028-cached-method-results.md) | `@Cached` and `@CacheEvict` in marlin-cache: results kept in memory or Redis by the generated subclass, keys from parameters and the tenant checked at build time, evictions after commit on every instance, transactions bypass the cache | Accepted, built |
| [0029](0029-metrics-ops-view-and-profiling.md) | Metrics in core (counters, gauges, timers with bounded tags) for requests, the JVM, pools, queues, caches and calls; marlin-ops serves them to Prometheus behind a token or `ops:view`, with a production view of one instance, JFR profiles on demand, pinned virtual threads and OTLP export | Accepted, built |
| [0030](0030-stored-enum-values.md) | `@Stored("P")` on enum constants: one stored form per enum (text codes or numbers, never positions), generated `<Enum>_Stored` mappings used by repositories, queries and `select()`, checked against `db/schema.json` and drafted into migrations | Accepted, built |
| [0031](0031-generated-tests.md) | `marlin g test c\|s\|res <Class>` writes route tests (success with an allowed caller, 400 per constraint, 401 and 403) and service scaffolds from the metadata, adding only missing methods; the metadata gains enums and services | Accepted, built |
