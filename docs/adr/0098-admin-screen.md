# 0098. An admin screen from entities

**Status:** In progress: phase 1 of 3 built · **Date:** 2026-12-30 · **Builds on:** [0015](0015-security-deny-by-default.md), [0025](0025-encrypted-columns-and-masked-values.md), [0042](0042-dev-ui-data-section.md), [0060](0060-batteries.md), [0072](0072-mfa-and-one-time-codes-as-features.md), [0092](0092-audit-entries-written-by-the-app.md)

## Context
Almost every app grows a back office: support looks up an account, fixes an order, refunds a
payment, hides a post. Teams write it again each time, or point a database tool at production
and give support staff SQL. ADR 0060 lists "an admin screen from entities" as a battery.

Django's admin is the reason many teams pick Django: register a model, and staff get list,
search, filter and edit screens with permissions and a history. Rails has Avo and
ActiveAdmin, Laravel has Filament and Nova. Spring and NestJS have no equivalent, so Java teams
buy or build one.

The Dev UI's Data section (ADR 0042) shows entities, but only in dev, and only their shape. An
admin screen is for production, for people who aren't developers, so its defaults have to be
safe: access, masking, audit and tenants.

## Decision

### AD1. `marlin add admin`, then entities one by one
```bash
marlin add admin
marlin g admin Order Account
```
- `marlin add admin` adds `marlin-admin` and writes `admin/AdminModule.java`, under
  `@Roles("admin")`.
- `marlin g admin Order` writes `OrderAdmin.java` into the app: code it owns and can change.
  Nothing is exposed until a class like it exists, so a new table never shows up in the admin
  by surprise.

```java
@Admin(entity = Order.class, label = "Orders",
       list = {"number", "customer", "status", "total", "createdAt"},
       search = {"number", "customer.email"})
@Roles({"admin", "support"})
public class OrderAdmin {

    private final Payments payments;

    public OrderAdmin(Payments payments) {
        this.payments = payments;
    }

    @AdminAction(label = "Refund", confirm = "Refund this order to the customer?")
    @Roles("admin")
    public void refund(Order order, RefundReason reason) {
        payments.refund(order, reason);
    }
}
```
- The processor checks every name in the lists against the record's components and relations,
  and each search against an index (ADR 0041): searching an unindexed column on a large table
  is a warning naming the `@Index` to add.
- `@AdminAction` methods are buttons. Their extra parameters become a form, validated like a
  request body.

### AD2. The screens
- **List:** the chosen columns, sort, filters for enums, booleans, dates and relations, search,
  and keyset paging, so a table of millions stays fast. Counts are estimates above a limit.
- **Detail and edit:** every component the role may see, with forms built from the record's
  types and constraints. Relations are links, and pickers with search for editing. A save goes
  through the repository, so validation, `@Unique`, optimistic locking and soft delete behave as
  they do in the app.
- **Create and delete** only where the admin class allows them (`@Admin(create = false)`).
- **History:** each row shows its audit entries, who changed what and when.

The UI ships inside `marlin-admin`, built the way the Dev UI is: plain pages from the server, no
Node build in the app, light and dark, keyboard and screen reader ready. The app owns the admin
classes and the API they generate (`/admin/api/...`), so a team can also write its own frontend
against that API.

### AD3. Safe by default in production
- **Access:** the module's roles, then each admin class's, then each action's (ADR 0015). Read
  and write can be split: `@Admin(write = @Roles("admin"))`.
- **Masked and encrypted values** (ADR 0025) show masked, unless the role has the
  `admin.reveal` permission. Revealing one is itself an audit entry.
- **Every write and action is audited** (ADR 0092), with the staff member as the caller. With
  `marlin.admin.reasons: true`, the screen asks for a reason, recorded with
  `AuditContext.because(...)`.
- **Second factor:** in prod, writes and actions need a recent second factor (ADR 0072), unless
  `marlin.admin.require-second-factor: false`.
- **Tenants:** staff see the tenant they're signed in to. Seeing all tenants needs the
  `admin.all-tenants` permission, and the list then shows the tenant column.
- **CSRF** protection on every form, since the admin uses cookie sessions.
- The admin is off until `marlin.admin.enabled: true`, and can be served on its own path or
  port (`marlin.admin.path`, `marlin.admin.port`), for example to keep it on an internal
  network.

### AD4. A dashboard and exports
- An optional `@AdminWidget` method returns a number, a short list or a series, shown on the
  admin's front page, such as orders today or failed payments.
- Lists export to CSV, streamed, with the same filters and access. Imports come with ADR 0060's
  import and export battery.

## Alternatives considered
- **Generate a React app into the project.** The code would be the app's, but every
  improvement to the admin would then need regenerating or merging, and apps would need Node.
  The API is generated and owned; the UI is a product that upgrades with Marlin.
- **Admin from every `@Table` automatically**, as the Dev UI does. That's right in dev and
  wrong in production: an opt-in class per entity decides what staff can touch.
- **Point teams at a database tool.** It skips validation, access rules, masking and audit.

## Not doing
- A page builder or a general low-code tool.
- MongoDB documents in the first phases. They can follow with the same admin classes.
- Customer-facing account pages. The admin is for staff.

## Phases
1. AD1 and the list and detail screens (read only), with access, masking, tenants and search.
2. Create, edit, delete and actions, with validation, audit, reasons, the second factor and
   CSRF.
3. Relation pickers, history, the dashboard and CSV exports.

## Consequences
- Staff get a back office on the first day, behind the same rules as the app's own routes.
- Production data is changed through the app's code, never by SQL, and every change is
  audited.
- Marlin maintains a UI product, with the design and accessibility work that comes with one.
- An entity's admin class can fall behind its record. The build checks the names, so a renamed
  field fails the build, not the screen.

## As built (phase 1, 2027-01-01)
- **Modules carry no access rule** (ADR 0034 fails the build on one), so there is no
  `AdminModule` under `@Roles("admin")`. Each admin class says who may open it, and `marlin g
  admin` writes `@Roles("admin")` on it. A class without a rule, with `@Public`, or with a
  `@Permission` rule (which needs a route's parameters) fails the build. `@SecondFactor` on the
  class applies to its screen.
- `marlin add admin` adds `marlin-admin` and its settings; it writes no files. `marlin g admin
  Order` writes `OrderAdmin` beside the module that provides Order's repository and lists it in
  that module's controllers, so no exports or imports change; `marlin g admin` adds the
  capability when the app hasn't. It fills `list` with the first six components that show and
  `search` with up to three `String` ones.
- The processor checks `list` and `search` against the record's components, and writes
  `<Admin>_Screen`, which builds an `AdminScreen` from the repository and the metamodel, plus two
  routes per class: `GET /admin/api/<table>` and `/admin/api/<table>/{id}`. A search on a
  component that isn't text, or is `@Encrypt`, fails the build. The index warning is left out:
  search is `lower(column) like lower(?)` for any part of the text, which a btree index can't
  serve. Dotted relation paths (`customer.email`) come with phase 3.
- The admin's routes stay out of `marlin-metadata.json`, so OpenAPI and the TypeScript client
  don't publish the staff API. `GET /admin` (the page) and `GET /admin/api` (the screens the
  caller may open) are registered at startup.
- Reads go through `repository.select()`, so tenants and soft deletes apply; the list pages by
  keyset (`slice`) with no counts. Sorting is by components that are never null: the id,
  `@CreatedAt`, primitives, and `NOT NULL` columns in `db/schema.json`. Enums and booleans
  filter by equality. The default order is `@CreatedAt` descending, else the id.
- Masking: `@Encrypt` values always show as `******` in this phase; revealing one, with an audit
  entry, comes with phase 2. `@Mask` values show as `@Mask` shows them in responses, whole only
  for a caller with its `unless` permission; `admin.reveal` comes with phase 2.
- `marlin.admin.enabled` (false) turns every admin route into a 404 until it's true; `marlin.
  admin.sign-in` (`/auth/session`) is where the page posts email and password for a session
  cookie, then `<sign-in>/second-factor` when a challenge comes back. The path is fixed at
  `/admin` for now; `marlin.admin.path` and `marlin.admin.port` come later. Seeing all tenants
  comes later too.
- The page is one HTML file with one script, in the Dev UI's colours, light and dark: sign-in,
  a list with search, filters, sortable columns and Previous and Next, and a row's detail. Every
  value goes in as text, under a content security policy, and the page is never cached.

## As built (sections and actions, 2027-01-02)
- Part of phase 2, for chat's reports (ADR 0099): a screen whose rows come from code. An `@Admin`
  class without `entity` (now optional) implements `AdminSection`: `columns()`, `filters()`,
  `searchable()`, `list(Query)` and `find(caller, id)`, and `act(...)` for its actions. The
  processor builds it like a controller, with its constructor's dependencies, and wires
  `GET /admin/api/<name>`, `/{id}` and `POST /{id}/{action}` behind its access rule, the same
  checks as an entity's class. `<name>` is the class's name without `Admin`, in kebab case. A
  section that doesn't implement `AdminSection`, one that also names an entity, or one with
  `list` or `search` fails the build.
- A row offers `AdminAction`s (name, label, destructive, reason), which ride on `Detail` as
  `actions`; entity screens offer none yet. The admin checks that the row still offers the
  action, that a needed reason is there (at most 500 characters), filter values against their
  options and `size` against 1 to 200, before the section sees them. The body is read as a map,
  so native images need no record metadata.
- Filters take a `preset`, the option a list opens on; the page then leaves out "Any".
- The page shows actions as buttons under the detail, with a short form: a reason box (required
  or optional), a confirmation line for destructive ones, and Cancel. It fetches the session's
  CSRF token from `GET <sign-in>` before posting, since `Sessions` checks `X-CSRF-Token` on
  every request that changes things. Success redraws the row with a notice.
- Not yet: create, edit and delete of entities, audit entries for actions, and reasons and a
  second factor for writes in general.
