# Contributing

Thanks for helping build Black Marlin.

## Layout

| Folder | What | Tooling |
| --- | --- | --- |
| `framework/` | Java 25 framework modules | Gradle (`./gradlew build`) |
| `examples/` | Example apps | Gradle |
| `cli/` | The `marlin` CLI | Rust (`cargo test`) |
| `docs-site/` | Documentation site | Docusaurus (`npm start`) |
| `docs/` | Vision, ADRs, brand | Markdown |
| `scripts/` | End-to-end checks | `scripts/e2e-generated-app.sh` creates apps with the CLI and runs their tests |

## Rules

- Read [docs/01-vision.md](docs/01-vision.md) first. A feature enters the core only if most apps
  need it and it justifies its startup and memory cost.
- Final Java features only, no preview APIs in framework code (ADR 0005).
- No reflection, scanning or proxies in wiring (ADR 0002).
- Error messages name the fix.
- Record significant decisions as ADRs in `docs/adr`.
- Apache 2.0. By contributing you agree your work is licensed under it.
