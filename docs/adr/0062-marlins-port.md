# 0062. Marlin's port: 6275

**Status:** accepted; built · **Date:** 2026-12-24 · **Builds on:** [0056](0056-workspaces-and-libraries.md)

## Context
New apps listened on 8080. On a developer's machine 8080 is usually taken already: by Tomcat and
Spring Boot apps, Jenkins, Temporal's UI, proxies and other containers. The first `marlin dev`
then fails with "port in use". Postgres has 5432 and Kafka 9092; a Marlin app had nothing of its
own.

## Decision
- **6275 is Marlin's port.** It spells "MARL" on a phone keypad. IANA lists 6270-6299 as
  unassigned. Browsers don't block it, and it's below the operating systems' ephemeral ranges.
  `Marlin.DEFAULT_PORT` is the framework's default, and `marlin new` writes `port: 6275` and
  `${PORT:6275}` for prod.
- **6275-6299 is Marlin's range.** `marlin g app` gives each workspace app the next port not used
  by another app. `marlin dev` with several apps gives each its own.
- **In dev, a taken port moves.** When another program holds a port of the range, the app takes
  the next free one up to 6299 and logs it. `marlin dev` makes the same choice before starting, so
  the addresses it prints and opens are right.
- **Elsewhere it never moves.** Load balancers, probes and containers expect a fixed port, so
  outside dev a taken port fails startup with a message naming the fix.
- Deployment files (`marlin add docker`, `kubernetes`, compose) use the prod profile's port, so
  apps created with 8080 keep working. The HTTP client scaffold's placeholder for another local
  service is 6276, the second app's port.

## Consequences
- New apps rarely meet a taken port, and several apps on one machine fall into place.
- Apps created before keep their port; only new defaults change.
