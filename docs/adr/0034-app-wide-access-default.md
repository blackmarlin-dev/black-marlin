# 0034. An app-wide access default

**Status:** accepted; built · **Date:** 2026-12-19 · **Amends:** [0015](0015-security-deny-by-default.md)

## Context
ADR 0015 denies by default. Every route, directly or through its controller, declares `@Public`,
`@Authenticated`, `@Roles` or `@Permission`, and a route that declares none fails the build. In
most apps nearly every controller then carries the same line, `@Authenticated`, which `marlin g c`
writes once the app has security. It's one line per controller, but it reads as boilerplate, and
developers coming from NestJS expect one global guard with `@Public()` for the exceptions.

The build error exists for one mistake: forgetting the rule on a route that needed a stricter one.
An admin controller without `@Roles("ADMIN")` fails the build today. That safety must not disappear
silently.

## Decision
- **One opt-in declaration.** An access annotation on the root module sets the rule for routes that
  declare none:
  ```java
  @Authenticated
  @Module(imports = {...})
  public final class AppModule {}
  ```
  Only `@Authenticated` is allowed there. `@Public` as a default would open every forgotten route,
  and `@Roles` or `@Permission` as a default hides which routes are really meant to be restricted.
  Any other access annotation on a module, or `@Authenticated` on a module that isn't the root,
  fails the build and names the fix.
- **Resolved at build time.** The processor reads the root module's annotation and treats a route
  without its own rule, or its controller's rule, as `@Authenticated`. No guard is installed at
  runtime and nothing is found by scanning: the generated wiring says the same thing it would say
  if the annotation were on the controller.
- **Without the declaration, nothing changes.** Apps keep ADR 0015's build error. New apps from
  `marlin new` don't declare the default unless asked (`marlin new --auth-default`), so no one gets
  the looser rule without choosing it.
- **Visible everywhere access is shown.** The access map in `marlin-metadata.json` records the
  source (`"from": "app default"`). `marlin routes` prints `AUTHENTICATED (app default)`, and the
  Dev UI and OpenAPI show the same. A reviewer can still list every route that relies on the default.
- **`marlin security diff` counts it.** Adding the default, or removing a controller's `@Roles` so
  a route falls back to it, makes routes more open and fails the diff like any other loosening.
- **Generators follow the app.** `marlin g c` and `marlin g res` don't write `@Authenticated` when
  the app declares the default. They still write `@Public`, `@Roles` or `@Permission` when asked.
  Generated access tests still check 401 on every route that falls back to the default.

## Consequences
- One line per controller goes away, and `@Public`, `@Roles` and `@Permission` stand out as the
  exceptions.
- A forgotten `@Roles` on a sensitive route now means "any signed-in user" instead of a build
  error. The `(app default)` label in the access map and the security diff in CI are what catch it.
  That trade is why the default is opt-in.
- Processor checks to add, each with a failing-build test: the default on a module that isn't the
  root, and an access annotation other than `@Authenticated` used as the default.
- The metadata change (`access.from`) goes into `cli/src/metadata.rs` and the OpenAPI builder in the
  same change.

## As built (2026-12-23)
- The processor finds the root module, the one no other module imports. `@Authenticated` there
  covers it and every module reachable through its imports. `@Authenticated` on an imported module
  fails the build, naming the importer and saying to move it to the root. `@Public`, `@Roles`,
  `@Permission`, `@RoleGroup` or `@PermissionGroup` on any module fails the build. The no-rule error
  now mentions the default as one of its fixes.
- A route on the default is wired exactly like an `@Authenticated` route. The wiring comment adds
  ", the app default", and the access JSON in `marlin-metadata.json` adds `"from": "app default"`.
- `marlin routes` prints `signed in (app default)`, matching the other summaries, instead of the
  `AUTHENTICATED (app default)` sketched above. `/openapi.json` adds
  `x-marlin-access-from: app default` and says "(the app's default)" in the description, from
  `marlin contract` and from the running app alike. The Dev UI's routes table shows each route's
  access under its handler.
- `access.lock.json` records `"from": "app default"` only on routes that use it, so locks written
  before this change still compare cleanly. `marlin security diff` has two new kinds:
  - `ON DEFAULT` fails: a route that had its own rule now relies on the default, even when both
    say "signed in";
  - `OWN RULE` doesn't fail: a route left the default for a rule of its own that's no more open.
  Adding the default doesn't by itself change a route that already had a rule.
- `marlin new --auth-default` needs `security` in `--features` and says so. `marlin g` (controller,
  resource, gRPC service) reads `AppModule` and, when the default is there, writes a comment in
  place of the access line. `@WithUser` in generated tests stays, so the 401 checks still run.
- Tests: five processor tests in `AccessTest`, CLI tests for `new`, `g`, `routes` and the security
  diff, an OpenAPI test app with a root `@Authenticated` module, and an e2e step that creates an
  app with `--auth-default`, generates a controller, checks 401, and shows the diff failing once a
  controller's own `@Authenticated` is removed.
