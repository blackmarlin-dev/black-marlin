# AGENTS.md

Guidance for AI coding agents working on the Black Marlin repository itself. (Apps created by
`marlin new` get their own AGENTS.md.)

## Layout and commands

| Area | Folder | Build and test |
| --- | --- | --- |
| Framework (Java 25) | `framework/marlin-*` | `./gradlew build` |
| Examples | `examples/*` | `./gradlew :examples:hello-modules:run --args="--profile=dev"` |
| CLI (Rust) | `cli/` | `cd cli && cargo test && cargo build` |
| Docs site | `docs-site/` | `cd docs-site && npm run build` |

## Rules

- Read `docs/01-vision.md` and `docs/adr/` before changing behaviour.
- Java: final features only, no preview APIs in framework code. No reflection, scanning or proxies
  in wiring; generated code must stay readable.
- Every error message names the fix.
- Core stays small: new capabilities go in their own `marlin-*` module and install through the
  `Feature` SPI or the style modules.
- The processor (`framework/marlin-processor`) is the contract between Java and the CLI: if you
  change `marlin-metadata.json`, update `cli/src/metadata.rs` and the OpenAPI builder together.
- Model names are configuration, never hard-coded.
- Don't claim performance numbers anywhere until `benchmarks/` measures them.
