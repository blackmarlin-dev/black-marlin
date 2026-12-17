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

Rule: no performance claim appears in the docs or README until it's measured here.
