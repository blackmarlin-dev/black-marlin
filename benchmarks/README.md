# Benchmarks

Measured here: startup to first response, idle and loaded RSS, p50/p99 latency, throughput and
CPU cost. Load comes from [oha](https://github.com/hatoo/oha). Code, hardware and results are
published together.

Planned: native images, JWT-authenticated routes, and Micronaut.

## What's here

- `frameworks/`: the same five routes (plain text, JSON, a validated POST, one row and twenty rows
  from Postgres) in Black Marlin, Spring Boot, Quarkus, NestJS on Express and on Fastify, and
  FastAPI. `frameworks/run.sh` checks that every app does the same work, then measures startup,
  memory, throughput, latency and requests per CPU-second; `--smoke` builds and checks every app
  without load. See `frameworks/README.md` for the fairness settings.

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
