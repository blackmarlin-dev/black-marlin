# marlin CLI

The Black Marlin command-line tool, written in Rust. One self-contained binary; no JDK needed to
create a project.

```bash
cargo build --release          # target/release/marlin
cargo test
```

| Command | What it does |
| --- | --- |
| `marlin new [name]` | Create a project (wizard without a name). `--db postgres`, `--features security,ai`, `--minimal` |
| `marlin g <kind> <name> [-p path] [--flat] [--dry-run]` | Generate code and register it in the nearest module |
| `marlin add / remove <capability>` | postgres, security, openapi, ai, dev-ui, native, format |
| `marlin start [profile] [-w]`, `marlin dev` | Build and run with profiles; `-w` restarts on change |
| `marlin build [--native]`, `test [--coverage]`, `lint`, `format`, `clean` | Gradle tasks |
| `marlin routes`, `graph [--format mermaid]`, `explain <module>` | Read `marlin-metadata.json` |
| `marlin doctor`, `config [profile]` | Setup checks; effective config with sources |
| `marlin mcp` | MCP server over stdio for coding agents |

Every command takes `--json` and `--project <dir>`.

Kinds and aliases: module (`m`, `mo`), controller (`co`), service (`s`), repository (`repo`),
guard (`gu`), interceptor (`itc`), middleware (`mi`), entity (`en`), dto, exception (`ex`),
validator (`va`), migration (`mig`), resource (`res`).

Code layout: `src/generate.rs` (path rules and `@Module` editing), `src/new_project.rs`,
`src/capabilities.rs`, `src/metadata.rs`, `src/mcp.rs`, templates in `templates/`.
