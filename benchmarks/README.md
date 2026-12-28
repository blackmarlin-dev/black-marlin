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
  without load. See `frameworks/README.md` for the fairness settings. `--suite data` runs finds,
  lists, inserts and versioned updates through marlin-data, Spring Data JPA, Panache and TypeORM;
  `--suite queries` runs a join and a report through marlin-data's two query builders and
  TypeORM's QueryBuilder, each checked against the same SQL; `--suite clients` calls an upstream
  through marlin-client's two styles, Spring's `RestClient`, HTTP interfaces and `RestTemplate`,
  Quarkus REST Client, and NestJS's `HttpService`, axios and undici (ADR 0088).

- `engines/`: the same Marlin app on the Helidon and JDK engines. `engines/run.sh` measures
  startup, memory, throughput and latency with oha; `--smoke` checks the harness without load.
  Results are written to `engines/results/` with the machine and settings.

- `gateway/`: what a gateway adds (ADR 0066, ADR 0088). The engines app is called directly, then
  through each gateway on the same machine, one at a time: marlin-gateway, and Spring Cloud
  Gateway 2026.0 on WebFlux (Netty) and on Web MVC (Tomcat, virtual threads), each with one
  route to the app. Plain text, JSON, a POST and a 10 ms wait. `gateway/run.sh` measures
  throughput, latency and requests per CPU-second with oha, waiting for full CPU speed before each
  gateway; `--smoke` checks that each gateway answers what the app answers, as CI does.

- `data/`: marlin-data against hand-written SQL on `Db` and Spring Data JPA 4.2 on Hibernate 7.4
  (HikariCP), on the same Postgres in Docker, measured with JMH: find by id, the 50 newest rows,
  insert one, insert 1,000, read-modify-update with a version check, and two keyset pages.
  `data/run.sh` starts and removes its own Postgres container; `--smoke` checks the harness in
  about a minute. Results go to `data/results/` with the machine and settings. Each stack is
  written the way its own documentation shows; JPA gets insert batching turned on, which Spring
  Boot leaves off.

- `jmh/`: micro-benchmarks of the hot paths with JMH (ADR 0046). One request through the whole
  pipeline in process, with no socket (plain text, JSON, a path parameter, a validated query
  parameter, a validated body, a refused body, no route), finding a route among 20 to 500, and
  JSON writing and reading. Each reports time and bytes allocated per operation. `jmh/run.sh
  --only <regex>` runs some; `--smoke` runs each once, as CI does.

Allocation per request is also a test: `tests/engines`' `AllocationTest` fails when a request
allocates more than `allocation-baseline.properties` allows, so growth is seen in review.

## A quiet machine

Every `run.sh` checks the machine before recording (`guard.sh`): the load average, other busy
processes, thermal throttling, Low Power Mode and battery on macOS, the CPU governor on Linux. A
failed check stops the run; `--force` records anyway and marks the report as forced. A run that
slowed down by its end is marked too. Smoke runs skip the check, since their numbers mean nothing.
The frameworks suite also waits before each app, up to 600 s (`--cool <seconds>`), for the CPU to
come back to full speed and the load to settle, since the app before heats a laptop; a report table
shows each app's machine before and after its load.

## Finding where the time goes

[PROFILING.md](PROFILING.md): which benchmark answers which question, JFR and async-profiler on
the benchmarks, reading allocation profiles, and how to propose a speed-up with its measurement.

Rule: no performance claim appears in the docs or README until it's measured here, on a machine
that passed the check.
