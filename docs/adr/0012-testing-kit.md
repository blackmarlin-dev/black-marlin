# 0012. The testing kit

**Status:** accepted · **Date:** 2026-12-17

## Decision
- **@MarlinTest(Module.class)** is a JUnit 5 extension in `marlin-testing`. It starts one
  `TestApp` per test class (shared with `@Nested` classes) and resolves test method parameters:
  `TestClient`, `TestApp`, `MarlinApp`, `Config`, or any provider by class or by its one
  implemented interface. Naming a feature module starts a slice: that module and its imports.
- **Overrides.** Generated wiring creates every provider through
  `c.provide(Type.class, () -> new Type(...))`. A dependency resolved from an interface is passed
  through `c.resolve(Interface.class, provider)`. `Container.override` set before wiring
  (`Marlin.create(root, beforeWiring, args)`, used by `TestApp.builder(...).override(...)`)
  replaces the provider, and the real one is never created. An unused override fails the test.
- **Test resources.** `TestResource` is a ServiceLoader SPI in `marlin-testing`: before the app
  starts, each one returns config to add. `marlin-testcontainers` provides Postgres: one
  container per test run, `db.*` pointed at it, Flyway migrating it. `marlin add postgres` adds it
  as a test dependency.
- **Docker contexts.** `marlin-testcontainers` registers a Testcontainers strategy for the current
  `docker context`, since Testcontainers only reads `DOCKER_HOST` and its own properties file.

## Why
- **Parameters, not field injection.** The extension resolves parameters through JUnit's API, so
  nothing reflects over test classes, in line with ADR 0002.
- **Overrides in the wiring, not proxies.** A `provide` call keeps the generated code readable,
  and the override takes effect before anything depends on the real provider, so its
  constructor never runs (no real payment client, no database pool).
- **Overriding interfaces.** Hexagonal projects inject ports. Replacing the port is the natural
  test seam there, so `resolve` lets an override of the interface win.
- **A real Postgres.** Generated apps use Postgres-specific SQL in migrations. H2 would let tests
  pass on SQL that production rejects.

## Consequences
- Tests of a postgres app need Docker. Without it, startup fails with a message that names
  `marlin.test.postgres.enabled: false`.
- Apps share one database across the test run; tests create their own data.
- Main's setup (`globalPrefix`, `.use(...)`) isn't applied in tests, because tests start from a
  module.
- Testcontainers' INFO logs are quieted by default (see the logging guide).
