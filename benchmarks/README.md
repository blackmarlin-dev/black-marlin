# Benchmarks

Planned. One reference app (REST, PostgreSQL, JWT auth) built in Black Marlin, Spring Boot,
Quarkus and Micronaut, in JVM and native modes.

Measured: startup to first response, idle and loaded RSS, p50/p95/p99 latency, throughput and
build time. Load comes from an existing Rust load generator such as
[oha](https://github.com/hatoo/oha). Code, hardware and results are published together.

## What's here

- `engines/`: the same Marlin app on the Helidon and JDK engines. `engines/run.sh` measures
  startup, memory, throughput and latency with oha; `--smoke` checks the harness without load.
  Results are written to `engines/results/` with the machine and settings.

- `data/`: marlin-data against hand-written SQL on `Db` and Spring Data JPA 4.2 on Hibernate 7.4
  (HikariCP), on the same Postgres in Docker, measured with JMH: find by id, the 50 newest rows,
  insert one, insert 1,000, read-modify-update with a version check, and two keyset pages.
  `data/run.sh` starts and removes its own Postgres container; `--smoke` checks the harness in
  about a minute. Results go to `data/results/` with the machine and settings. Each stack is
  written the way its own documentation shows; JPA gets insert batching turned on, which Spring
  Boot leaves off.

Rule: no performance claim appears in the docs or README until it's measured here.
