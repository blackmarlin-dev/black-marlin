# 0049. A contextual logging facade for application code

**Status:** declined · **Date:** 2026-12-22 · **Builds on:** [0008](0008-slf4j-api-with-marlins-own-console.md), [0029](0029-metrics-ops-view-and-profiling.md)

## Context
Application classes currently declare an SLF4J logger field for their class. `marlin g --log`
can scaffold it, but teams want to write `logger.info(...)` without declaring a field in every
class. NestJS offers a contextual logger, configurable levels and structured log fields; those
ideas fit Marlin's existing SLF4J API and backend.

JSR-269 processors can generate new files, but cannot add a field to an existing class. Lombok's
`@Slf4j` generates a field at compile time rather than using runtime reflection, but it changes
javac's internal AST and hides the generated member from the source. Black Marlin keeps its
generated code readable and avoids compiler-internal transformations.

## Proposal (declined)
- Add a small, static-importable facade in `marlin-logging`:

  ```java
  import static dev.blackmarlin.logging.Logs.logger;

  logger.info("Created user {}", userId);
  logger.atInfo().addKeyValue("userId", userId).log("Created user");
  ```

- Keep SLF4J and `marlin-logging` as the backend (ADR 0008). The facade adds ergonomic and
  contextual methods; it does not create another logging backend or output format.
- Support the familiar levels, exceptions, lazy messages and SLF4J-style structured fields. Keep
  the existing `marlin.log.*` level and format settings.
- Preserve Marlin's request context fields when logging during a request. Keep framework bootstrap
  logging on `System.Logger` as it is today.

## Open question
The static facade needs to choose a logger context. A call-site-aware context could use `StackWalker`
and a cache; a single global logger would lose per-class names and per-package level settings.
Prototype call-site lookup and confirm logger names, caller-location output and overhead before
choosing the context strategy. No reflection, classpath scanning or proxies are needed.

## Decision (2026-12-22): declined
Application classes keep the per-class field, which `marlin g --log` writes:

```java
private static final Logger logger = LoggerFactory.getLogger(UserService.class);
```

Why:
- **It would slow down disabled log calls.** Levels are set per class and package, so a shared
  static `logger` must find its caller (a `StackWalker` walk) before it can check the level. Today a
  disabled `logger.debug(...)` costs a volatile read and a comparison (`LevelCache`); with the
  facade every one would pay for a stack walk first, and disabled debug calls are the most
  frequent log calls in hot code. Marlin's performance goals rule that out.
- **What it offered already works with the field.** SLF4J 2's fluent API gives structured fields
  (`logger.atInfo().addKeyValue("userId", id).log("Created user")`), which marlin-logging prints in
  console and JSON output; suppliers in `addArgument(() -> ...)` give lazy values; every line
  already carries the request ID; levels and formats are `marlin.log.*` settings.
- Lombok's `@Slf4j` stays out: it rewrites javac's internal syntax tree, and the generated field
  isn't in the source.

Revisit only if a design checks the level without finding the caller first, at today's cost.

## Consequences
- Nothing changes: one line per class, written by `marlin g --log`, and disabled log calls stay
  as cheap as they are.
- Structured fields, lazy values and request IDs are documented in the logging guide, so teams
  coming from NestJS find them without a new API.
