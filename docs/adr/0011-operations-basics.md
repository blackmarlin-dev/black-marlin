# 0011. Migrations, health, graceful shutdown and the log format

**Status:** accepted · **Date:** 2026-12-17

## Decision
- **Migrations:** Flyway, in a new `marlin-flyway` module that `marlin add postgres` adds. It runs
  through a new `MarlinApp.beforeListen` hook: after features are installed, before the server
  accepts requests. It reads `db.url`/`user`/`password`, does nothing without a URL, and keeps
  Flyway's `clean` disabled. A failure stops startup with a message that names the fix.
- **Health:** core serves `/health/live` (no checks), `/health/ready` and `/health` (the same as
  ready). Ready means started, not stopping, and every provider implementing `HealthCheck` up. Checks
  run in parallel on virtual threads with a timeout. `Db` is a check. Details show only in dev and
  test unless `marlin.health.details` is set.
- **Shutdown:** readiness goes down first, then an optional `drain-delay`, then the engine stops
  and waits up to `shutdown-grace` for requests in progress, then `Lifecycle.onStop` in reverse.
  The pipeline counts requests in progress, so a cut-off is reported. `marlin dev` restarts with
  SIGTERM instead of killing the process.
- **Log format:** `marlin.log.format: text | json`, chosen by the team (`marlin new --log-format`,
  the wizard, config or `MARLIN_LOG_FORMAT`). JSON is rendered by marlin-logging from the same
  events as text: one object per line, with key-values as fields and the full stack trace.

## Why
- **Flyway** is the migration tool Java teams know, plain SQL files suit generated migrations,
  and since version 10 its core has few dependencies (Jackson is optional). Keeping it out of core
  and `marlin-data` keeps apps without a database free of it.
- **Before listening, not `onStart`.** `Lifecycle.onStart` runs once the server is listening, so a
  request could reach a table that doesn't exist yet.
- **Three endpoints** because liveness and readiness answer different questions. A liveness probe
  that checks the database restarts healthy processes during a database outage.
- **Readiness first on shutdown** so load balancers stop sending traffic before connections are
  refused.
- **The format is the user's choice.** Text is better for people at a terminal, JSON for
  collectors. Neither is right for every team, so Marlin doesn't pick one per profile.

## Consequences
- Generated projects with postgres turn migrations off in `application-test.yml` until
  Testcontainers support (roadmap step 6) gives tests a database.
- Flyway logs at WARN unless the app configures `org.flywaydb`; Marlin logs one summary line.
- Durations in config also accept `500ms`, `10s`, `2m` and `1h`.
- A custom engine must make `RunningServer.stop(grace)` wait for requests in progress, as the JDK
  engine does.
