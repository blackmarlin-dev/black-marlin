# AGENTS.md

Guidance for AI coding agents working in this Black Marlin project.

## Commands

| Task | Command |
| --- | --- |
| Run with the dev profile, restart on change | `marlin dev` |
| Run with a profile | `marlin start <profile>` |
| Tests | `marlin test` |
| Build | `marlin build` |
| Routes, module graph, one module | `marlin routes --json`, `marlin graph --json`, `marlin explain <module> --json` |
| Health check of the setup | `marlin doctor --json` |
| Generate code | `marlin g <kind> <name> [-p <path>] [--dry-run]` |
| Remove generated code | `marlin remove <kind> <name> [--dry-run]` (stops when other code still uses it) |

`marlin mcp` serves the same inspection and generation commands as MCP tools.

## Conventions

- NestJS-style modules: each feature is a package with a `*Module` class. Providers are private to
  their module unless listed in `exports`. The build fails on missing providers, unexported
  dependencies, cycles and route parameter mismatches; the error names the fix.
- Constructor injection only, one public constructor per provider or controller.
- Routes are denied by default: every controller or route has `@Public`, `@Authenticated`,
  `@Roles(...)` or `@Permission(...)`, and the build fails without one. If `AppModule` has
  `@Authenticated`, routes without a rule are for signed-in callers ("app default"); still give a
  route `@Roles` or `@Permission` when it needs more, and never remove a rule just because the
  default covers it. Never mark a route `@Public` to make an error go away; ask which callers it's
  for. Lists match any name; `match = ALL` needs every one. Checks that need the request's data are
  a `Rule<T>` in `@Permission(rule = ...)`, not code in the handler. Shared role or permission sets
  are groups (`@RoleGroup.Members` on a String constant, then `@RoleGroup(Groups.X)`). Who holds a
  role is data: grant it with `AccessAdmin` (marlin-access) or the identity provider, never with
  `if (user.id().equals(...))` in code. `marlin routes --json` shows each route's access; after
  changing access, run `marlin security diff` and explain any route that became more open.
  Tests sign in with `@WithUser` or `client.as(TestUser.of("id").roles(...))`, not real tokens.
- Passwords and sign-in belong to `Accounts` (marlin-accounts, `marlin add accounts`): never hash
  passwords, compare them or mint tokens yourself, and never return `Account` (it holds the hash)
  from a route; map it to a view record. Service API keys come from `IssuedApiKeys.issue`.
  Browser sign-in uses `Sessions` cookies: keep the `X-CSRF-Token` check, never turn CSRF off or
  read the session cookie yourself. Set cookies with `ctx.cookie(Cookie.of(...))`. Browser
  origins go in `marlin.cors.origins`, never `*` with credentials.
- State that must hold across instances (locks, counters, shared caches) goes in `Redis` (marlin-redis),
  always with a TTL; caches that other instances' changes make stale implement `Broadcast.Subscriber`.
- Generated wiring is readable Java under `build/generated/sources/annotationProcessor`. Never
  edit it: change the module and rebuild.
- Errors: throw `HttpStatusException` (or a subclass); clients get RFC 9457 problem JSON.
- Writes that must not run twice (payments, orders) get `@Idempotent`. Service methods that make
  several database changes get `@Transactional`; the class and method must not be final.
- Routes anyone can call repeatedly (sign-in, sign-up, password reset, expensive searches) get
  `@RateLimit(requests = ..., per = "PT1M", by = RateLimit.By.IP)`. Behind a proxy, set
  `marlin.server.trusted-proxies` so `ctx.clientAddress()` and the limits see the real client.
- Security-relevant actions of your own (refunds, exports, admin changes) get
  `Audit.success("area.verb", targetId, Map.of(...))`; never put secrets in the details. Marlin
  already records sign-ins, denials, rate limits, role and key changes.
- Config: `application.yml` + `application-<profile>.yml`; secrets come from `.env` or the
  environment through `${VAR}` placeholders. Never commit `.env`. Read a feature's settings
  through a record, not `config.getString`: `@Config("payments") record PaymentsConfig(URI
  gatewayUrl, @Default("10s") Duration timeout) {}`, asked for in a constructor. List it in a
  module's `config` (and `exports` to share it) when only that module should read it. Keys are kebab case (`payments.gateway-url`, or `PAYMENTS_GATEWAY_URL`); unknown keys under
  the prefix stop startup. Check a profile with `marlin config check --profile prod`. A value that
  must change without a restart is `Live<T>` (read it with `.get()` each time). Passwords and API
  keys are `Secret` components (call `.reveal()` where used; never log or store the result) and
  never get a `@Default`. With marlin-secrets, `marlin secrets set <key> --profile prod` encrypts
  one into `secrets-prod.yml`; never write a secret value into a file or a command line yourself,
  and never read or print `.marlin/keys/`.
- Logging: SLF4J (`private static final Logger log = LoggerFactory.getLogger(X.class)`), never
  `System.out`. Don't add Logback: `marlin-logging` is the backend. Levels go in
  `marlin.log.levels.<package>` in application.yml. `marlin.log.format` is text or json (one
  object per line; key-values become fields), chosen by the team: don't change it unasked.
- Health: `/health/live` (the process answers), `/health/ready` (started, not shutting down, and
  every provider implementing `HealthCheck` is up; `Db` is one). Add a `HealthCheck` provider for
  other dependencies the app can't work without.
- Data access: a `@Table` record and a `@Repository` interface extending `CrudRepository<Row, Id>`,
  listed in the module's providers; Black Marlin generates the JDBC at build time. Writes are
  explicit (`insert`, `update`, `upsert`; no cascades). Add queries by method name
  (`findByStatusOrderByCreatedAtDesc`) or `@Query` (import `dev.blackmarlin.data.Query`, not the
  HTTP one): a condition like `"status = :status"` or full SQL. Optional filters use
  `repo.select().where(Order_.status.eq(s))...`; long lists use `.slice(size, cursor)` (keyset),
  not `page()`. Load related rows with a record that starts with the entity, such as
  `record OrderDetails(Order order, Customer customer, List<OrderItem> items)` returned by
  `findDetailsById`: one query per component, never a loop of queries. For many-to-many through
  a join table, `@Via(table = "order_tags") List<Tag> tags`. Declare the indexes queries rely on
  with `@Index` and unique values with `@Unique` on the record (a duplicate then answers 409 naming
  the field); `marlin g migration` drafts them. Put `@QueryBudget(n)` on
  routes that read the database: over it, tests fail with the statement that repeated. `@TenantId` rows are
  filtered by the current tenant in every query; never bypass it with raw `Db` SQL. `@DeletedAt`
  makes deletes soft (extend `SoftDeleteRepository` for `restoreById`/`purgeById`); full-SQL
  `@Query` must then say `deleted_at is null`. `@CreatedBy`/`@UpdatedBy` are filled from the
  signed-in principal; don't set them from request bodies.
- Database changes: a new `src/main/resources/db/migration/V<n>__<name>.sql` (`marlin g migration
  <name>`). Flyway runs it once at startup. Never edit a migration that has already run. If the
  project has `db/schema.json`, run `marlin db sync` after adding a migration or changing a
  `@Query` (it needs Docker) and commit the file: the build checks `@Table` records and `@Query`
  SQL against it and fails when it's stale.
- Deployment files: `marlin add docker` (Dockerfile, plus compose.yaml for the app's services),
  `marlin add kubernetes` (Kustomize under k8s/) and `marlin add github-actions` / `gitlab-ci`.
  Rerun them after `marlin add postgres` or `redis`; files you've edited are kept unless `--force`.
  Images package `marlin build` output; never put secrets in them or in committed k8s files.
- Other services: `marlin g client <name>` writes an `@HttpClient` interface (methods with
  `@Get`/`@Post`/... and `@Param`, `@Query`, `@Header`, `@Body` parameters) that the build
  implements; its URL is `marlin.clients.<name>.url`. Don't write HTTP calls by hand with
  `java.net.http` or another library. Failed calls throw `HttpCallException`; uncaught, they
  answer 502. Test with `StubServer` from marlin-testing.
- Files: return `Download.file(path)` (or `bytes`/`ranged`/`stream`) from a route to send a file;
  Range and 304 are handled. Take uploads with an `@Form` record whose `Upload` components carry
  `@MaxSize("5MB")` and `@ContentType("image/*")` (checked against the file's bytes). `@Body` is
  JSON only. Uploads live until the request ends: move them with `transferTo` first, or keep them
  in storage (`marlin add storage`): `storage.put(Keys.unique("avatars", upload.extension()), upload)`,
  then return `storage.download(key)`. Storage is local disk, S3 or memory by config; don't write
  files to disk or call S3 by hand. `storage.url(key, ttl)` and `uploadUrl(...)` sign links.
- Server-rendered pages (`marlin add template`, jte; or `marlin add handlebars`): return
  `View.of("orders/list").with("orders", list)` from a route; templates live in `src/main/jte`
  (`@param` lines declare typed inputs, and mistakes fail the build) or
  `src/main/resources/templates/*.hbs`. Output is HTML-escaped; never use `$unsafe`/`{{{ }}}` on
  user input. With cookie sessions, forms carry `<input type="hidden" name="_csrf" value="${csrfToken}">`.
- Email (`marlin add mail`): inject `Mailer` and call `mailer.queue(Email.to(user.email()).subject("...")
  .template("emails/welcome", Map.of(...)))`, which sends after the transaction commits and retries;
  `mailer.send(...)` sends now and throws `MailException`. Don't open SMTP connections or build MIME by
  hand. Style email templates with inline `style` attributes. Tests read emails with
  `mailer.memory().await("ada@example.com", Duration.ofSeconds(10))`.
- Scheduled work (`marlin add scheduler`): `@Cron("0 0 3 * * *")` or `@Every("5m")` on a public
  method of a provider, taking nothing or a `JobContext`. Stack annotations for several schedules
  on one job; `@Every(value = "1d", at = "09:00")` for a time of day, and
  `@Every(value = "3mo", on = "last", at = "18:00")` or `@Every(value = Repeat.WEEKLY, on = {"MON", "THU"})`
  for days of the week, month or year (`m` is minutes, `mo` months). Don't start threads or
  executors for this. Jobs are off in the test profile: test them by calling the method.
- Background work (`marlin add queue`): add jobs with `queues.of("emails", Email.class).add(...)`
  (options: `.job(p).id(...).delay(...).priority(...).attempts(...).add()`), and run them with
  `@Worker("emails")` on a public provider method taking the payload (and optionally `QueueJob`).
  Workers run at least once, so make them safe to repeat. In tests, `queues.awaitIdle(timeout)`.
- Once-only work across instances (`marlin add locks`): `locks.tryRun("rebuild-index", lease, () -> ...)`
  runs it unless another instance is, and `try (Lock lock = locks.acquire(name, lease, wait))` holds a
  lock (`LockUnavailable`, a 409, when the wait runs out). Pass `lock.token()` to conditional writes
  (`where lock_token < ?`) so a lapsed holder's late write is refused. Don't hand-roll locks with
  `select ... for update` or Redis `SETNX`. For work that runs all the time on one instance, put
  `@Leader("feature:name")` on a public provider method that takes nothing; it's interrupted when
  the lock is lost or the app stops, so loop while `!Thread.currentThread().isInterrupted()`.
  With locks, scheduled jobs never overlap across instances.
- Tests: `@MarlinTest(AppModule.class)` starts the app once per test class on a free port with the
  `test` profile; take `TestClient` or any provider as a test method parameter. Name a feature
  module instead of AppModule to start only that slice. Replace a provider with
  `TestApp.builder(AppModule.class).override(Type.class, fake).start()`. With postgres, tests get
  their own database in Docker (marlin-testcontainers) and migrations run on it.
- Prefer `marlin g ...` over hand-writing new modules, so registration and tests stay consistent.
  To delete generated code, use `marlin remove <kind> <name>` rather than deleting files: it takes
  the class out of its module too. When it says other code still uses the class, change that code
  first; don't pass `--force` to get past it.

## Layout

{{layoutRules}}

`marlin g` follows this layout. Keep hand-written classes in the same places. Changing
`architecture` in marlin.yml only affects files generated afterwards.

## Modules

<!-- marlin:modules:start -->
<!-- marlin:modules:end -->
