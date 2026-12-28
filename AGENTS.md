# AGENTS.md

Guidance for AI coding agents working on the Black Marlin repository itself. (Apps created by
`marlin new` get their own AGENTS.md.)

## Layout and commands

| Area | Folder | Build and test |
| --- | --- | --- |
| Framework (Java 25) | `framework/marlin-*` | `./gradlew build` |
| Engine contract tests | `tests/engines` | `./gradlew :tests:engines:test` (every engine runs one suite; add a test here for engine behaviour) |
| Fuzz tests (request parsers) | `tests/fuzz` | `./gradlew :tests:fuzz:test` replays saved inputs; `scripts/fuzz.sh [30s] [target]` fuzzes with Jazzer (add a target when Marlin parses new request input) |
| MongoDB integration tests | `tests/mongo` | `./gradlew :tests:mongo:test` (Testcontainers; needs Docker) |
| Benchmarks | `benchmarks/*` | `benchmarks/engines/run.sh --smoke`, or without `--smoke` when oha is installed; `benchmarks/data/run.sh [--smoke]` and `benchmarks/frameworks/run.sh [--smoke]` (Docker; frameworks also needs Node and Python); `benchmarks/jmh/run.sh [--smoke] [--only <regex>]` for the hot paths; `benchmarks/gateway/run.sh [--smoke]` for what a gateway adds. Each refuses a busy or throttled machine unless `--force`; see `benchmarks/PROFILING.md` |
| Examples | `examples/*` | `./gradlew :examples:hello-modules:run --args="--profile=dev"` |
| CLI (Rust) | `cli/` | `cd cli && cargo test && cargo build` |
| Docs site | `docs-site/` | `cd docs-site && npm run build` |
| Generated apps | `scripts/` | `scripts/e2e-generated-app.sh` (after changing the processor, templates or `marlin new`/`g`) |
| Deployments and native images | `scripts/` | `scripts/deploy-check.sh` deploys a generated app to a throwaway kind cluster (after changing `k8s/` templates or `deploy.sh`; needs Docker, kubectl and kind); `scripts/native-check.sh` builds apps natively (needs GraalVM in `GRAALVM_HOME`) |

## Rules

- Read `docs/01-vision.md` and `docs/adr/` before changing behaviour. When you build part of an
  ADR, update its status and its index row (statuses in `docs/adr/README.md`), then run
  `python3 scripts/check-adrs.py`.
- Java: final features only, no preview APIs in framework code. No reflection, scanning or proxies
  in wiring; generated code must stay readable.
- Every error message names the fix. Every processor check has a failing-build test in
  `framework/marlin-processor/src/test`; add one with each new check.
- Core stays small: new capabilities go in their own `marlin-*` module and install through the
  `Feature` SPI or the style modules.
- The processor (`framework/marlin-processor`) is the contract between Java and the CLI: if you
  change `marlin-metadata.json`, update `cli/src/metadata.rs` and the OpenAPI builder together.
- Model names are configuration, never hard-coded.
- Don't claim performance numbers anywhere until `benchmarks/` measures them.
