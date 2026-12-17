# Architecture decision records

Short records of decisions and why they were made. Add one per decision: copy the format of
0001, number it, and keep it to one screen.

| ADR | Decision | Status |
| --- | --- | --- |
| [0001](0001-nestjs-style-first.md) | NestJS-style modules first; Express style next; more styles through a Style SPI | Accepted |
| [0002](0002-readable-compile-time-wiring.md) | Wiring is generated at compile time as readable Java | Accepted |
| [0003](0003-rust-for-tooling-only.md) | Rust for the CLI and tooling; the runtime is pure Java | Accepted |
| [0004](0004-jdk-engine-for-the-skeleton.md) | The skeleton runs on the JDK HTTP server until the engine spike | Accepted |
| [0005](0005-java-25-final-features-only.md) | Java 25 baseline, final features only | Accepted |
| [0006](0006-agentic-in-two-directions.md) | Agentic in two directions: agents in apps, agents driving the framework | Accepted |
| [0007](0007-jackson-3-and-snakeyaml-engine.md) | Jackson 3 for JSON and SnakeYAML Engine for config, behind Marlin's own APIs | Accepted |
| [0008](0008-slf4j-api-with-marlins-own-console.md) | SLF4J as the logging API, rendered by Marlin's own console backend; core stays on System.Logger | Accepted |
| [0009](0009-transactional-through-generated-subclasses.md) | @Transactional through generated subclasses; inject an interface from its one provider | Accepted |
| [0010](0010-project-layouts-chosen-at-creation.md) | Project layouts (layer, feature, hexagonal, modular) chosen with `marlin new --arch`; generators follow them | Accepted |
| [0011](0011-operations-basics.md) | Flyway in its own module, three health endpoints, readiness-first graceful shutdown, text or JSON logs chosen by the team | Accepted |
| [0012](0012-testing-kit.md) | Testing kit: @MarlinTest, slices, overrides through generated `provide` calls, test resources such as Postgres in Docker | Accepted |
