# 0098. An admin screen from entities

**Status:** Proposed, after launch · **Date:** 2026-12-30 · **Builds on:** [0015](0015-security-deny-by-default.md), [0025](0025-encrypted-columns-and-masked-values.md), [0042](0042-dev-ui-data-section.md), [0060](0060-batteries.md), [0072](0072-mfa-and-one-time-codes-as-features.md), [0092](0092-audit-entries-written-by-the-app.md)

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
