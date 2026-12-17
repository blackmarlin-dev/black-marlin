---
title: The marlin CLI
---

# The marlin CLI

Every command takes `--json` for machine-readable output and `--project <dir>`.

| Command | What it does |
| --- | --- |
| `marlin new [name]` | Create a project; a wizard without a name |
| `marlin g <kind> <name>` | Generate code and register it |
| `marlin add <capability>` / `remove` | postgres, security, openapi, ai, dev-ui, native, format |
| `marlin start [profile] [-w]` | Build and run with profiles; `-w` restarts on change |
| `marlin dev` | `marlin start dev --watch` |
| `marlin build [--native]` | Distribution in `build/install`, or a native executable |
| `marlin test [--coverage]`, `lint`, `format`, `clean` | Gradle tasks |
| `marlin routes` | Every route, handler and guard |
| `marlin graph [--format mermaid]` | The module graph |
| `marlin explain <module>` | What a module owns, exports, imports and serves, and who imports it |
| `marlin doctor` | JDK, build, config, `.env` safety, metadata freshness |
| `marlin config [profile]` | Effective config with sources |
| `marlin mcp` | MCP server over stdio for coding agents |

## Generate

| Kind | Aliases | Registered in the module's |
| --- | --- | --- |
| module | `m`, `mo` | `imports` |
| controller | `co` | `controllers` (with a test) |
| service | `s` | `providers` (with a test) |
| repository | `repo` | `providers` |
| guard | `gu` | `providers` |
| validator | `va` | `providers` |
| interceptor, middleware | `itc`, `mi` | register with `.use(...)` in Main |
| entity, dto, exception | `en`, `dto`, `ex` | — |
| migration | `mig` | `src/main/resources/db/migration/V<n>__name.sql` |
| resource | `res` | the whole CRUD feature, imported by the parent module |

## Where files go

Paths are packages counted from the base package in `marlin.yml`. Dots and slashes mean the same.

- `-p user.service`: exactly `user/service/`.
- `-p user`: the `user` folder nearest the base package. Several at the same depth is an error that
  lists them (a prompt in a terminal); none creates it.
- No `-p`: inside `src/main/java/...`, the current package; otherwise a folder named after the item
  (`marlin g s users` writes `users/UsersService.java`). `--flat` skips the folder.
- The item is registered in the nearest module up the folder tree, else `AppModule`.
- Names follow Java conventions: `user-service` becomes the package `userservice` and the class
  `UserServiceModule`.

`--dry-run` shows the plan. Generators never overwrite files, and refuse to run on a dirty git tree
unless you pass `--force`.
