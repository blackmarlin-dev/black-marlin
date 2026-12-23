# 0060. Batteries

**Status:** proposed; phase 1 before launch · **Date:** 2026-12-24 · **Builds on:** [0017](0017-deployment-files-from-capabilities.md), [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0033](0033-typescript-client.md)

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

## Not doing
- A plugin marketplace or third-party plugin loading at runtime. A battery is a module the
  build wires, like any other. Third-party batteries are ordinary libraries (ADR 0056).
- Batteries that hide their tables or routes inside a jar. The app owns its schema and its API.

## Consequences
- Common features become `marlin add <battery>` with tables, routes and tests written for the
  app, instead of days of work or a long prompt.
- Each battery adds a module and an e2e step. Core doesn't grow.
- The order after launch is a plan, not a promise. It changes with what users ask for.
