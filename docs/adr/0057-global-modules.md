# 0057. Global modules

**Status:** accepted; built · **Date:** 2026-12-24 · **Builds on:** [0039](0039-config-scoped-to-modules-and-chosen-sources.md), [0056](0056-workspaces-and-libraries.md)

## Context
In Marlin, a provider can inject another module's provider only when its module imports a
module that exports it. That keeps boundaries visible, and the build checks them.

Some providers are wanted almost everywhere: a clock, an audit writer, a mailer, a tenant
resolver, a company-wide HTTP client. Each feature module then imports the same module, and a
new module that forgets to fails the build with "none of its imports export it". NestJS solves
this with `@Global()`: the module is imported once, in the root, and its exports can be injected
anywhere.

NestJS's version has a known cost. A global module hides where a dependency comes from, and
teams overuse it until boundaries stop meaning anything. Marlin needs the convenience with
limits that keep the module graph readable.

## Decision

### `@Global` on a module
```java
@Global
@Module(providers = {SystemClock.class, AuditWriter.class}, exports = {Clock.class, AuditWriter.class})
public final class CommonModule {}

@Module(imports = {CommonModule.class, OrdersModule.class, BillingModule.class})
public final class AppModule {}
```
Every module in the app can now inject `Clock` and `AuditWriter` without importing
`CommonModule`.

### The limits, each checked by the build
- **Only exports are global.** Providers the module doesn't export stay private to it, as in
  any module.
- **The root imports it, once.** A `@Global` module is imported by the root module: the one no
  other module imports. Another module that imports it fails the build: "OrdersModule imports
  CommonModule, which is @Global: its exports are visible everywhere once AppModule imports it.
  Remove it from OrdersModule's imports." The one exception is another `@Global` module that
  needs it.
- **Global modules come first.** Each module's generated wiring lists, in `globals()`, the
  global modules whose exports it uses. They're wired before it, like its imports, so their
  exports are ready whatever the order of the root's imports. A test that starts one feature
  module (`@MarlinTest(OrdersModule.class)`) gets those global modules too.
- **Someone imports it.** If no module imports a global module, nothing sees its exports. A
  provider that needs one fails the build: "OrdersController needs Stamp, which CommonModule
  exports. CommonModule is @Global, but no module imports it: import it once, in the root
  module."
- **No cycles through a global.** A module that the global module imports, directly or through
  other modules, can't use that global's exports: it starts before the global does. The build
  names the chain and says to move the shared provider into a module both import.
- **`@Global` needs `@Module`.** On any other class, the build fails and says so.

### Visible where modules are shown
- The processor records `"global": true` on the module in `marlin-metadata.json`.
- `marlin explain <module>` says "Global: its exports can be injected in every module", and
  `marlin graph` marks the module `(global)`.
- The Dev UI's Modules section labels it "global".

### Libraries
`@Global` is kept in the class file. A library's global module is global in any app that reaches
it through imports: imported by the app's root module, or by the library's own root module,
which the app imports.

### As built (2026-12-24)
- `@Global` is in marlin-annotations. `ModuleWiring` gained a default `globals()` method, and
  `ModulesStyle` wires a module's globals before its imports, so wiring from older processors
  keeps working.
- The processor collects the global modules reachable from the modules it compiles, including
  those in library jars, with their exports and everything each imports. It adds their exports
  to each module's visible types, except for modules inside a global's own import tree. A
  generated wiring lists a global in `globals()` only when its code asks the container for one of
  that global's exports, or re-exports one.
- `GlobalModulesTest` covers each rule with a failing build, and starts the app twice: from the
  root, which imports the feature module before the global one, and from the feature module
  alone.

## Not doing
- **Making a module global without `@Global` on it**, for example from configuration or an
  importing module's choice. Whether a module is global is part of its contract.
- **Global providers outside modules.** The core types `Config`, `ConfigReloader`, `MarlinApp`
  and `Container` are already available everywhere, and stay as they are.
- **`forRoot` and `forFeature`.** Marlin's equivalents are `@Provides` factories and
  module-scoped `@Config` records (ADR 0039).

## Consequences
- Cross-cutting providers are declared once, and new feature modules don't need boilerplate
  imports.
- Where an injected type comes from is less visible in the importing module's annotation. The
  build's limits, `marlin explain`, `marlin graph` and the Dev UI make up for that.
