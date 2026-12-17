# 0008. SLF4J as the logging API, rendered by Marlin's own console backend

**Status:** accepted · **Date:** 2026-12-17

## Decision
Apps write logs with the SLF4J 2 API (`LoggerFactory.getLogger(MyService.class)`). A new module,
`marlin-logging`, is the SLF4J provider. It doesn't use Logback or Log4j. It also installs a
`System.LoggerFinder` and a java.util.logging handler, so the framework, the JDK and libraries all
print one format. New projects depend on it by default.

`marlin-core` keeps logging through `System.Logger`, with no dependency. It logs requests and the
startup banner as objects (`RequestLog`, `StartupBanner`). marlin-logging lays them out in
columns, and any other backend prints their `toString()`.

Defaults: one line per event, aligned columns, colour only on a terminal (`NO_COLOR` and
`FORCE_COLOR` honoured), library stack frames folded, everything on standard output. Settings are
`marlin.log.level`, `marlin.log.levels.<prefix>`, `marlin.log.color` and `marlin.log.frames`.

## Why
- **Developers see the console on every run.** The JUL default prints two lines per event with a
  lambda's name as the source, and that was the first thing users asked to change.
- **SLF4J is already there.** HikariCP, Flyway and Testcontainers log through SLF4J, so a Marlin
  logger API would still need SLF4J adapters to cover them. With SLF4J, their output looks like
  the app's with no extra setup.
- **Logback is more than we need.** It brings XML configuration and features a console renderer
  doesn't use. A small provider that we own keeps the format and the config keys in Marlin's
  hands, and keeps the JSON output planned for production on the same event model.

## Consequences
- An app that adds Logback or another SLF4J backend next to marlin-logging gets SLF4J's "multiple
  providers" warning. It should drop one of the two.
- marlin-logging changes JVM-wide state: it replaces JUL's console handler and sets JUL levels.
  That's acceptable for an application framework, and the module documents it.
- The request log moved from inside the middleware chain to the end of the pipeline. It now
  reports the status the client actually got: errors used to be logged as 200.
- Structured JSON output (step 5 of the roadmap) becomes a second renderer of the same events.
