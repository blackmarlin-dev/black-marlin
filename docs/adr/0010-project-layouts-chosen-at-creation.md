# 0010. Project layouts chosen at creation

**Status:** accepted · **Date:** 2026-12-17

## Decision
`marlin new <name> --arch <key>` picks the folder layout and saves it in `marlin.yml` as
`architecture: <key>`. Every `marlin g` after that follows it. There are four layouts:

| Key | Inside each feature package |
| --- | --- |
| `layer` (default) | `*Module` at the root; `controller/`, `service/`, `repository/`, `dto/`, `entity/`, `enums/`, `exception/`, `guard/`, `validator/` |
| `feature` | Everything side by side (the layout before this ADR) |
| `hexagonal` (`hexa`) | `domain/` (entities, port interfaces), `application/` (services), `adapter/web/`, `adapter/persistence/` |
| `modular` (`mod`) | `api/` (what other modules may use), `internal/` (the rest) |

The processor enforces the modular boundary in any project: a class in `<module package>.internal`
can't be exported by its module or listed by another module. The rule applies only when the
package before `.internal` holds a `@Module`, so library packages named `internal` are unaffected.

## Why
- **Teams arrive with a layout in mind.** Choosing once at creation, then having generators follow
  it, is cheaper than moving files after every `marlin g`.
- **Layer by default.** The layer layout groups by feature first and by kind inside it. It is what
  NestJS and Spring developers expect to see, and it stays navigable as a feature grows.
- **Hexagonal needs no new mechanism.** A service asks for the `PaymentsRepository` port and the
  module provides `InMemoryPaymentsRepository`. ADR 0009's interface injection binds them at
  compile time.
- **Modular boundaries are only useful if the build checks them.** NestJS `exports` already hides
  providers from other modules. The `internal` rule extends that to classes a module lists, without
  reflection or a test-time verifier.

## Consequences
- Marlin never converts a project between layouts. Changing `architecture` affects only files
  generated afterwards.
- Projects created before this ADR have no `architecture` key. They are treated as `feature`,
  which matches their files, and `marlin doctor` suggests adding the key.
- Layer and hexagonal sub-packages make generated classes public and import each other.
- Hexagonal services take plain values (`create(String name)`), so the application doesn't depend
  on the web adapter's request DTOs.
- Explicit port bindings, for two adapters of one port, are still planned. `marlin doctor` doesn't
  yet warn when files drift from the layout.
