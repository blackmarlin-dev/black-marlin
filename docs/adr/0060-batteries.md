# 0060. Batteries

**Status:** In progress: phase 1 of 4 built · **Date:** 2026-12-24 · **Builds on:** [0017](0017-deployment-files-from-capabilities.md), [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0033](0033-typescript-client.md)

## Context
Marlin covers the plumbing: HTTP, data, security, queues, events, mail, files, locks. Above that
plumbing, most apps write the same features again, and in 2027 they increasingly pay an AI model
to write them: webhooks, feature flags, test data, organisations and invitations,
notifications, imports and exports, an admin screen. Each one is a few days of work and a source
of subtle bugs, such as unsigned webhooks, flags that flip per request, or invitation links that
never expire.

The TypeScript client (ADR 0033) showed what works: generated code the developer owns, built from
what the build already knows, so nobody writes or prompts for it. Batteries should work the same
way, and the CLI should be the reason developers stay in a Marlin project.

## Decision

### How every battery is built
- **Its own module, installed with `marlin add`.** Core stays small. A battery is a `marlin-*`
  module that installs through the `Feature` SPI or the style modules.
- **The app owns what's visible.** `marlin add` writes the battery's migration, and its
  controllers where it has routes, into the app as ordinary code to edit. The module keeps the
  logic that shouldn't be forked, such as signing, retries and evaluation.
- **Customisable through providers.** Behaviour that varies between businesses sits behind an
  interface with a default. The app replaces it by declaring a provider, which the processor
  wires as usual.
- **Configuration under `marlin.<battery>.*`,** checked by `marlin config check`.
- **Seen everywhere:** a Dev UI section, typed TypeScript client calls for its routes, a guide
  page, and an e2e step.
- `marlin remove <battery>` takes out what `marlin add` wrote, as for every capability.

### Phase 1, before launch
1. **Webhooks (marlin-webhooks).**
   - **Outgoing.**
     - `webhooks.send("order.paid", payload)` delivers to every endpoint subscribed to that
       event, for the current tenant when tenancy is on.
     - Each delivery is signed with the Standard Webhooks headers (`webhook-id`,
       `webhook-timestamp`, `webhook-signature`, HMAC-SHA256).
     - Deliveries go through the queue, with retries and backoff. An endpoint is disabled after
       repeated failures.
     - Endpoints, with their secrets encrypted with `marlin.encryption`, and a delivery log are
       stored in tables.
     - A generated `WebhookEndpointsController` lets the app's customers add endpoints, rotate
       secrets, see deliveries and redeliver.
   - **Incoming.** `@VerifyWebhook("stripe")` on a route checks the signature and timestamp
     before the handler runs, and answers 401 otherwise. Schemes: Standard Webhooks, Stripe,
     GitHub, Paystack, and a configurable HMAC header. Secrets come from configuration. Replays
     are refused through the idempotency store.
2. **Feature flags (marlin-flags).**
   - `flags.on("new-checkout")` is decided once per request, from rules: on or off, per tenant,
     per role, per account, or a percentage rollout by a stable hash of the account, so a user
     doesn't flip between requests.
   - Flags in configuration are fixed for a deployment. Flags in the `marlin_flags` table can
     change at runtime: the Dev UI toggles them in dev, and `Flags` changes them in code. Every
     change is an `Audit` event.
   - `@Flag("new-checkout")` on a route or controller answers 404 while the flag is off for the
     caller.
   - The TypeScript client gets `flags()`, which returns the caller's evaluated flags, never the
     rules.
3. **`marlin seed`.**
   - Fills the dev database with realistic rows built from the `@Table` records. It respects
     column types and sizes, enums, `@Unique`, relations and many-to-many tables, and `--count`
     sets how many rows. `--seed 42` gives the same rows every time.
   - `marlin g seed <name>` writes a seeder class for data the app needs by name, such as an
     admin account or a product catalogue. `marlin seed` runs the seeders first, then the
     generated rows.
   - It refuses to run against the prod profile.

### After launch, in this order
4. **Organisations and invitations (marlin-orgs):** organisations, members with roles per
   organisation, email invitations with expiring single-use links, switching organisation, tied
   to tenancy and marlin-access.
5. **Notifications (marlin-notifications):** `notify(account, notification)` sends to each
   channel the account has turned on, with per-account preferences and templates. Channels:
   - in-app: a table, plus an inbox in the TypeScript client, live once ADR 0043's server-sent
     events land;
   - email, through marlin-mail;
   - SMS, through the existing `CodeSender`;
   - push, through FCM (ADR 0063's marlin-firebase) and an APNs adapter.

   ADR 0101 designs it in full.
6. **Firebase (ADR 0063, marlin-firebase):** `marlin add firebase` for Firebase ID tokens as the
   app's sign-in, App Check on routes, and push through Firebase Cloud Messaging, on Firebase's
   REST APIs without the Admin SDK.
7. **Audit logs on data (ADR 0061):** who changed what and when, basic or advanced.
8. **Import and export:** CSV and Excel imports into `@Table` records, with a preview, a
   validation report per row and large files run on the queue; streaming CSV export routes.
9. **An admin screen from entities:** list, search and edit `@Table` records behind roles,
   generated as code the app owns.
10. **Payments:** Stripe and Paystack checkout and subscriptions, built on incoming webhooks.

The CLI grows alongside the batteries:
- `marlin try POST /orders` calls a route on the running app as a dev test user, with the body
  from the route's record and a coloured response;
- `marlin upgrade` moves an app to a new framework version and rewrites code for each breaking
  change, citing the ADR.

## Phases
1. Webhooks, feature flags and `marlin seed`.
2. Organisations and invitations, notifications, Firebase (ADR 0063), `marlin try`.
3. Import and export, `marlin upgrade`.
4. The admin screen and payments.

ADR 0061 (audit logs) is built on its own, first after launch.

## Phase 1 as built: webhooks
- **Module and installation.** marlin-webhooks needs marlin-queue. `marlin add webhooks` needs
  `postgres`, `queue` and `security` (its admin routes need a signed-in caller), and writes:
  - the `marlin_webhooks` migration;
  - `webhooks/WebhooksModule`, which imports the modules that provide `Db` and `Queues`;
  - `WebhookEndpointsController`, under `@Roles("admin")`, and its test.
- **Delivery.** `Webhooks` registers its own worker on the `webhooks` queue, as marlin-mail does.
  - The body is `{"type", "timestamp", "data"}`, signed for each of the endpoint's current
    secrets (two during a rotation's overlap).
  - Redirects aren't followed. 2xx succeeds. 410 turns the endpoint off at once.
  - Defaults: 8 attempts with `exponential 30s`. After 5 deliveries in a row fail every
    attempt, the endpoint is turned off.
- **Addresses.** Customers choose the URLs, so outside the dev and test profiles endpoints need
  https and an address that isn't loopback, private, link-local, carrier-grade NAT or unique
  local. The address is checked when the endpoint is added and again before each delivery.
  - DNS can still change between the check and the connection; an egress proxy closes that gap
    where it matters.
- **Tenancy.** The builder takes the current tenant as a `Supplier<String>`, so marlin-webhooks
  doesn't depend on marlin-data's `Tenants`.
- **Receiving.**
  - `@VerifyWebhook` is read by the processor by name and becomes an interceptor that runs
    before the route's other interceptors. The build refuses it on a route that isn't `@Public`.
  - Repeats are found in the app's `IdempotencyStore`: by the sender's delivery id where it
    sends one, otherwise by a hash of the signature. A handled repeat gets 200 without running
    the handler; a failed handler is forgotten, so a retry runs it again.
- **Dev UI.** In dev, a Webhooks section lists the endpoints (on, off with the reason, failures
  in a row) and the latest deliveries with their state, answer, attempts and error. Secrets are
  never sent to the page.

## Phase 1 as built: flags
- **Module and installation.** marlin-flags. `marlin add flags` needs `postgres` and `security`
  (its admin routes need a signed-in caller), and writes:
  - the `marlin_flags` migration;
  - `flags/FlagsModule`;
  - `FlagsController` and its test.
- **The controller.** `GET /flags` is `@Public` and returns the caller's flags as names and on or
  off; flags with `client: false` are left out. The rules routes and `PUT` and `DELETE
  /flags/{name}` are under `@Roles("admin")`. The TypeScript client calls `GET /flags` as
  `api.flags.current()`, named from the route like any other call; it needs no special case in
  the generator.
- **Rules.** A flag is on if any rule matches. `enabled: false` wins over every rule.
- **Percentages.** The SHA-256 of `flag:account` picks a bucket from 0 to 99, so raising the
  percentage keeps everyone who was in. Callers who aren't signed in aren't part of a
  percentage.
- **Configuration.** Every key under `marlin.flags` is a flag. The module has no settings of its
  own there, so a flag can never clash with a setting's name. Flag names have no dots, which
  keeps the keys unambiguous.
- **One answer per request.** Answers are kept in a request attribute, so a flag is decided once
  per request. Database flags are read again at most every 10 seconds (`refreshEvery` on the
  builder), and at once after a local change.
- **Public routes.** `Principal.current` is only set once a non-public route's access check has
  run, so `Flags` identifies the caller with `AccessCheck.caller` through the app's
  authenticators. That's how a flag can be on for a role on a `@Public` route. Credentials that
  don't check out are treated as no one.
- **`@Flag`.** The processor reads it by name and adds `FlagInterceptor`, the controller's first
  and then the method's. As the app starts, it fails if any route uses `@Flag` without a `Flags`
  provider, and warns about flags nobody has set.

## Phase 1 as built: seed
- **A one-off command in core.** `MarlinApp.command(name, description, work)` adds a command, and
  `--marlin.run=<name>` runs it: the app installs its features and runs its startup tasks
  (migrations), then runs the command instead of authenticators, `onStart` and the port, and
  exits with its code. An unknown name lists the commands and exits with 2. marlin-data adds
  `seed` whether or not the Dev UI is on. This is the hook for other one-off work later.
- **Where it runs.** `marlin seed` builds the distribution and starts it with `--profile=dev` (or
  `--profile`), `--marlin.run=seed` and `--marlin.seed.*` (`count`, `seed`, `only`, `skip`,
  `tenant`, `rows`). The app reads `.env` itself, so the database is the one `marlin dev` uses.
  The prod profile is refused by the CLI and again by the command.
- **What it knows.** The processor's `marlin-data.json` gained `values` per column: an enum's
  `@Stored` codes, or its constant names. The rest comes from the database at run time:
  `information_schema.columns` for types, sizes, nullability, defaults, identity and generated
  columns; `pg_constraint` for foreign keys, including multi-column ones; `pg_index` for unique
  sets; and `pg_enum` for Postgres enum labels. A table that a record names but the database lacks
  is skipped with a note to add its migration.
- **Order.** Tables with required keys to other chosen tables wait for them. A nullable key, or
  a key to the table itself, doesn't make it wait. Many-to-many tables are tables without a record
  that have keys to two chosen tables and nothing else required. A cycle of required keys stops
  with a message pointing to a seeder and `--skip`. `marlin_*` tables and Flyway's history are
  never filled.
- **Values.** Each table has its own `Random`, seeded from `--seed` and the table's name, so
  `--only` doesn't change the other tables' rows. A row clashing with a unique set, existing or
  new, is made again; after three tries the clashing columns get a number added. Each row is
  inserted on its own, outside a transaction, so a failure leaves the rows before it. Encrypted
  columns go through `Sql.encrypt`, and their blind index through `Sql.index` with the same plain
  value.
- **Seeders.** `Seeder` (`seed()`, `order()`) is a provider like any other, found among the
  container's instances and run before the generated rows. `marlin g seed <name>` writes one into
  `seed/`, and the first time also `seed/SeedModule`, which imports the module providing the `Db`.
  The root module imports `SeedModule`, since it doesn't import the database module itself.

## Not doing
- A plugin marketplace or third-party plugin loading at runtime. A battery is a module the
  build wires, like any other. Third-party batteries are ordinary libraries (ADR 0056).
- Batteries that hide their tables or routes inside a jar. The app owns its schema and its API.

## Consequences
- Common features become `marlin add <battery>` with tables, routes and tests written for the
  app, instead of days of work or a long prompt.
- Each battery adds a module and an e2e step. Core doesn't grow.
- The order after launch is a plan, not a promise. It changes with what users ask for.
