# Changelog

All notable changes to Black Marlin are recorded here. Versions follow
[semantic versioning](https://semver.org); before 1.0, a minor version can change the API.

## Unreleased

- **HTTP:** `@Body` takes a list or a map, such as `@Body List<NewOrder> orders`: the item type
  reaches the JSON reader through `ctx.body(TypeReference)`, new on `Context`, and the metadata,
  OpenAPI and the TypeScript client carry the full type. A generic body whose items have
  constraints still fails the build, naming the record to wrap them in.
- **CLI:** `marlin db sync` runs the Postgres the app runs. Without `--image` it takes
  `marlin.test.postgres.image`, then the Postgres image in the app's compose file (its folder or a
  folder above, up to the repository root; pgvector, PostGIS and TimescaleDB images count), then
  `postgres:17-alpine`, and the summary says which.
- **Data:** `@StoredLowercase(ExecutionState.class)` on any class of the app stores an enum by
  its constants' lowercase names (`WAITING_HUMAN` as `waiting_human`), for enums that can't carry
  `@Stored` because they live in a library or a framework-free module (ADR 0102). Repositories,
  queries, `select()` and the schema check use the mapping, as for `@Stored`.
- **CLI:** `marlin g entity --from-table` adds `@Version` to a `version` integer or bigint column
  with `default 0`, and `@TenantId` to a `tenant_id` column even before the app provides
  `Tenants` (the build then names the provider). A `version` without a default stays plain.
- **Admin:** marlin-admin, an admin panel from entities (ADR 0098, phase 1). An `@Admin` class
  names a `@Table` record, its list's columns and the text columns to search, under its own
  `@Roles` or `@Permission`; the build checks each name and writes the screen and its
  `/admin/api/<table>` routes. Staff sign in at `/admin` with a session cookie and get a list
  with search, enum and boolean filters, sorting and cursor paging, and each row's details,
  read through the repository so tenants and soft deletes apply. `@Encrypt` values show as
  `******` and `@Mask` values masked. Read only in this phase, and off until
  `marlin.admin.enabled: true`. `marlin g admin Order Account` writes the classes beside the
  modules that provide their repositories, adding marlin-admin the first time.
- **Admin:** sections, screens whose rows come from code rather than a table. An `@Admin` class
  without `entity` implements `AdminSection`: its columns, filters (with a `preset` the list
  opens on), one page of rows and one row. It's built like a controller, with what its
  constructor asks for, and served at `/admin/api/<name>`, the class's name without `Admin`
  (`ChatReportsAdmin` is `chat-reports`). A row can offer `AdminAction`s, which the page shows
  as buttons, asking for a reason when one is needed and to confirm destructive ones, and posts
  to `/admin/api/<name>/{id}/<action>` with the session's CSRF token. The admin checks filter
  values, page sizes, reasons and that the row offers the action before the section sees them.
- **Chat:** reported messages in the admin (ADR 0099, now built). `marlin add admin` in an app
  with chat, or `marlin add chat` in one with admin, writes `chat/ChatReportsAdmin`, a "Chat
  reports" section at `/admin` for staff with the `admin` role. It opens on the open reports,
  oldest first. A report shows the message as it was reported, as it is now and its earlier
  texts; moderators dismiss it or delete the message for everyone, and the reason they give is
  kept as its resolution. `Chat.reportPage` pages reports by cursor and `Chat.reportById` reads
  one.
- **CLI:** `marlin new`, `marlin add docker` and the pipelines no longer say Black Marlin isn't on
  Maven Central. The pipelines' build-from-source step stays, for versions built from main, and
  is skipped unless you set its variable. A failed build that reads Maven Central only now says a
  version or module may not be published, and how to use Maven Local.
- **CLI:** `marlin dev` lists its keys under the app's banner once the app is ready, one to a
  line, and on one line after each restart; `o` and `d` show only when the app has the Dev UI and
  the API docs. The app's output passes through marlin, which keeps it in colour with
  `FORCE_COLOR`. A workspace lists the keys once every service is ready. An app with
  marlin-devices no longer counts as having the Dev UI.
- **Chat:** push notifications for members who aren't connected (ADR 0099, phase 2). After a
  message commits, chat calls the app's `ChatPush` for each member with no open connection,
  after `marlin.chat.push-delay` (3s); reading a conversation to the end withdraws what was
  sent. `marlin add notifications` in an app with chat, or `marlin add chat` in one with
  notifications, writes `chat/ChatNotices` with the `chat.message` and `chat.mention` types:
  a conversation's messages group into one notification, muting `chat:<id>` mutes it, and
  mentions still arrive.
- **Notifications:** digests, grouping and delivery tracking (ADR 0101, phase 2). A notification
  with a key replaces the account's unread one with that key and stands for both, in the inbox
  and on devices; `withdraw(account, key)` takes them back, with a silent push, and
  `Delivery.after(...)` waits before sending. Each account chooses how often per type and
  channel (instantly, hourly, daily or weekly), when its digests go, and a daily cap per
  channel; quiet hours and snoozes gather what they hold into one digest. Pushes carry the
  unread badge. Every delivery, the inbox included, records queued, sent, delivered, read,
  failed, bounced, skipped or expired, with `status(id)`; a rate limit per type, `Retry-After`
  and email bounces are handled. `sendDue()` sends what's due, for tests.
- **Notifications:** marlin-notifications (ADR 0101, phase 1). A `@Notification` record is a
  type accounts can turn on and off; `Notifications.notify` keeps it in the account's inbox in
  the caller's transaction and, after the commit, sends it by push through Firebase and by
  email, on the queue when the app has one. Each account chooses channels per type, quiet
  hours, a snooze and muted keys; `required` and `urgent` types get through. The inbox has
  unread counts, read and read-all, and live updates over server-sent events.
  `marlin add notifications` writes the migration, module, controller and an example type, and
  `marlin ts-client` types each inbox item's data by its type. `record-only: true` records what
  would be sent, for tests.
- **Firebase:** `FirebaseAuth` (ADR 0063, phase 3) makes custom tokens, signed with the service
  account's key or on Google Cloud through IAM, and session cookies from fresh ID tokens.
  `users()` gets, disables, enables and deletes users, ends their sessions and sets their custom
  claims. `marlin.firebase.auth.check-revoked` refuses the tokens of deleted and disabled users,
  and those from before their sessions were ended. `RoleClaims` copies the roles marlin-access
  grants into each user's claims. `FakeFirebase.auth()` keeps users in tests.
- **Access:** `DatabaseAccessSource.Builder.onRolesChanged` tells a listener the roles a subject
  has after each `grantRole` and `revokeRole`.
- **Docs:** push messages have their own page under Techniques.
- **Docs:** the docs moved to [docs.blackmarlin.dev](https://docs.blackmarlin.dev), and
  blackmarlin.dev is the landing page. Links to `blackmarlin.dev/docs/...` still reach the same
  page, and `curl -fsSL https://blackmarlin.dev/install.sh | sh` is unchanged.
- **Data:** `@Json` components can be lists and maps, such as `@Json Map<String, Object>` for
  free-form JSON or `@Json List<Line>`, encrypted or not. The build refused them before, although
  `marlin g entity` writes `@Json Map<String, Object>` for `json` fields and `--from-table` for
  jsonb columns, and an unannotated map was told to add `@Json`.

## 0.1.0 (2027-01-01)

The first public release.

- **Core:** the NestJS style with modules and providers checked at build time (cycles included),
  `@Global` modules, modules imported from library jars, validation, `async`/`await` on virtual
  threads, interceptors, `@Transactional`, `@Idempotent`, health endpoints and graceful shutdown.
  `Response<T>` chooses a status and headers as the route runs; `@ErrorStatus` and `ErrorMapper`
  give your own exceptions their answers over HTTP and gRPC. `@Authenticated` on the root module
  can be the access rule for every route without one. Records get `@Builder` and `@With`, and a
  `@Mapper` interface becomes a generated mapper whose mistakes fail the build. `AppEvents` and
  `@OnEvent` carry events between modules, after the commit or on a virtual thread if you ask.
- **Config:** profiles with `.env` (`marlin.config.env-files` chooses which), YAML imports
  (`optional:`, `classpath:`, `{profile}`), typed `@Config` records checked at startup and scoped to
  a module with `@Module(config = ...)`, `config.get(key, Type.class)` for one key, `Live` values
  reloaded while the app runs, secrets from files, age-encrypted files in git, Vault, AWS Secrets
  Manager and Google Secret Manager, credentials rotated without downtime, and
  `marlin config check --strict`. A list in a later file replaces the earlier list.
- **Servers:** Helidon and JDK engines on port 6275, with limits on request lines, headers,
  timeouts and connections, strict path decoding, request parsers fuzzed in CI, ETags with 304s,
  and gzip for responses and request bodies when you turn it on.
- **Real time:** server-sent events from a route that takes an `EventStream`, and WebSockets
  (`marlin add websockets`): `@Socket` classes with typed `@OnMessage` handlers, access checked at
  the upgrade and per message, rooms across instances, limits on every connection, and
  `@Presence` for who's online and their status. Both reach every instance through Redis.
- **Chat:** `marlin add chat` (ADR 0099) writes direct and group conversations, a
  `/chat` socket, routes and a test into the app, on the marlin-chat library: messages
  ordered by a per-conversation `seq` and stored once per client id; sent, delivered and read;
  unread counts; one sync cursor for catching up; typing and presence; groups with one owner,
  admins and members; replies, mentions, reactions, edits, deletes and files; threads, pins
  and full-text search; blocking, reports for moderators, a rate limit, message filters,
  retention, forgetting an account, text encrypted at rest and tenants kept apart; a
  `ChatEvent` for each step; and `api.chat.live()` in the TypeScript client, which sends
  delivered receipts and catches up after a reconnect. `Sockets.users(...)` sends to many
  accounts, `TestUser.subject()` gives a test user's id, and config durations take days
  (`90d`).
- **Security:** deny-by-default access with roles, permissions and groups, JWT and OIDC (roles and
  permissions from nested claims such as Keycloak's), API keys, accounts with Argon2id and cookie
  sessions, second factors (`marlin add mfa`: TOTP, recovery codes, step-up), one-time codes
  (`marlin add otp`), sign-in with OAuth2 providers, devices and "remember this device", network
  checks (ASN, country, Tor), tenants from subdomains, an `Encryptor` for any value, CORS, rate
  limits, security headers and audit events. `marlin identity check` compares a workspace's
  scopes and audiences. When one authenticator refuses a credential, the ones after it are still
  asked, and a 401 says what each found wrong.
- **Firebase:** `marlin add firebase` (ADR 0063, phases 1 and 2) signs callers in with Firebase ID
  tokens and session cookies, checked against Google's keys without the Admin SDK or
  credentials: roles from custom claims, the Auth emulator in dev and test, and Firebase users
  linked to accounts if wanted. `@UseGuards(AppCheck.class)` lets only the genuine app through,
  and `LimitedUseAppCheck` takes each token once. `Push` sends through Firebase Cloud Messaging
  to accounts' devices and topics, retried through marlin-queue, and deletes tokens FCM says are
  gone; apps with a database get `POST`/`DELETE /me/push-tokens`. `FakeFirebase` signs test
  tokens and keeps test pushes, and the Dev UI shows recent checks and pushes.
- **Data:** repositories generated at build time on Postgres, with queries checked against the
  schema, result shapes, tenancy, soft delete, audit columns, query budgets, encrypted columns,
  `@Stored` enum codes, `@Mask` in responses, and Flyway migrations. `select()` joins through
  relation paths and reads projections, aggregates and subqueries, locks rows and updates in bulk;
  `createQueryBuilder` takes TypeORM's syntax. A javac plugin fails the build on query mistakes.
  `@Column` takes JPA's attributes and checks them against the schema, and `marlin g migration`
  drafts the change. `@Audited` records each change with who made it, and `AuditLog` writes and
  reads entries of your own. `Money` keeps amounts at their currency's decimals, in tables too.
  `marlin seed` fills the dev database. A database that's down answers 503.
- **MongoDB:** `@Document` records with generated codecs and validators, repositories with derived
  finders, checked `@Query` and `@Aggregate` templates, references, tenancy, versions,
  transactions, `@Encrypt`, migrations, `@OnChange` listeners on change streams, and a Kafka
  outbox.
- **Services:** HTTP clients by service name (config, Kubernetes DNS or Consul), Redis, `@Cached`,
  scheduled jobs with readable schedules (`@Every("2w")`, `on = {"MON", "THU"}`, `"last"`,
  `Repeat.QUARTERLY`, checked at build time), job queues, locks and `@Leader`, streamed downloads
  and `@Form` uploads, file storage, server-rendered pages with jte or Handlebars, email, Kafka
  events with an outbox, gRPC services and clients from `.proto` files (with guards and
  interceptors), webhooks sent and verified, and feature flags. W3C trace context goes with every
  call, event, job and webhook the app makes.
- **Gateway:** `marlin add gateway` makes an app an API gateway, with routes to URLs or service
  names, an access rule on every route, streamed bodies, Java filters, and retries on another
  instance. `--routes-to` writes the routes from the other apps of a workspace.
- **Workspaces:** `marlin new acme --workspace` holds several apps and libraries in one build.
  `marlin dev` runs them all, `--project` picks some, one `compose.yaml` and one dev cluster run
  each service once, and libraries can be published to a Maven repository.
- **Deployment:** Dockerfiles that start with Java's AOT cache, native images
  (`marlin build --native`), Kubernetes files, and GitHub Actions or GitLab pipelines that deploy
  an environment per branch and roll back a failed rollout (`marlin add deployment`), tested on a
  kind cluster in CI.
- **Dev UI:** routes, modules, config, queries, logs, queues and schedules (in words, with the next
  three runs). With marlin-data, a Data section and an SQL workspace: tables in tabs, an editor
  that completes names, plans drawn as trees, and with `marlin.dev.console.writes: true`, edits
  that wait for Commit or Roll back. Sections for app events, WebSockets, MongoDB documents,
  locks, webhooks, flags, devices and networks. Light and dark themes. It exists only in the `dev`
  profile and answers only requests from this machine.
- **TypeScript client:** `marlin ts-client` writes one file, a folder, or an npm package
  (`--package`), from the code or from a running app (`--from`). Each response carries the API's
  fingerprint in a `Marlin-Api` header, so a client generated for another version warns. A query
  cache refreshes what a change affects, with hooks for React, Vue, Svelte and Angular (or
  TanStack Query), data kept across reloads, changes queued offline, and live updates from other
  users. Server-sent events and typed WebSockets with reconnects and presence.
- **Tools:** OpenAPI, AsyncAPI and Swagger UI, a production ops view, `@MarlinTest`, the `marlin`
  CLI and its MCP server (with `marlin contract check`, `marlin services`, `marlin g test` and
  `marlin package`), `marlin add` and `marlin remove` for several capabilities at once (`remove`
  deletes the files `add` created that you haven't edited), `marlin-ai`, and Docker, Kubernetes
  and CI files. `marlin g entity` takes a field list and writes the record, its migration and its
  repository; `marlin remove <kind> <name>` undoes `marlin g`; `marlin scaffold --from` starts
  from an OpenAPI contract; `marlin graph` draws the modules as a tree; `marlin java install`
  installs Java 25. Output is in colour at a terminal.
- **Docs:** sections in the order you learn them, a six-part First steps tutorial, pages for
  readers coming from Spring Boot, NestJS and Express, and five recipes tested against real
  services. The examples are built and tested, and the errors quoted come from real runs.
- **Benchmarks:** `benchmarks/` compares Marlin with Spring Boot, Quarkus, NestJS and FastAPI
  (apps, data access, query builders and HTTP clients) and the gateway with Spring Cloud Gateway,
  and refuses to record on a busy or throttled machine. JMH covers the request path.
