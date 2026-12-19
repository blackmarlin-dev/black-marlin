# 0035. Choosing and renaming the base package

**Status:** accepted, built · **Date:** 2026-12-19

## Context
`marlin new orders` writes `com.example.orders` unless `--package` is passed or the wizard's
"Base package" question is answered. Most people skip both, so real apps ship as `com.example`.
Changing it later by hand means moving folders in main and test, then editing every `package` and
`import` line, `group` and `mainClass` in `build.gradle.kts`, `base-package` in `marlin.yml`,
logger names in `application.yml` and the package named in `AGENTS.md`. Missing one breaks the
build, or worse, leaves a logger setting that silently stops matching.

## Decision
- **`marlin package <new.package>` renames the base package.** It reads `base-package` from
  `marlin.yml` and:
  - moves every file under `src/main/java/<old>` and `src/test/java/<old>` to the new folders,
    keeping the sub-packages (`<old>.orders.dto` becomes `<new>.orders.dto`), and removes the
    folders it emptied;
  - rewrites the old package wherever it stands as a whole name, in dotted form
    (`com.example.orders`, `com.example.orders.Main`) and path form (`com/example/orders`), in
    the project's text files: sources, Gradle files, YAML, properties, Markdown, JSON and
    Dockerfiles. `com.example.ordersapi` and `xcom.example.orders` are left alone;
  - skips `.git`, `build`, `.gradle`, `node_modules` and `.marlin`, plus `.env` (it holds secrets
    and never names packages) and the encrypted `secrets-*.yml` files;
  - runs `./gradlew clean compileJava compileTestJava`, because stale processor output under the
    old package would otherwise be picked up. `--no-build` skips it.
- **Safe to undo.** It refuses to run when `git status` shows changes, so `git` can undo the whole
  rename; `--force` runs anyway. `--dry-run` lists the files it would move and edit and changes
  nothing. A new package that nests in the old one, or the other way round
  (`com.acme` → `com.acme.orders`), works, because every file is read before any is written.
- **A default package prefix per machine.** `marlin defaults set package-prefix com.acme` saves it
  in `~/.config/marlin/defaults.yml` (`$XDG_CONFIG_HOME` when set, `%APPDATA%` on Windows). From
  then on `marlin new orders` writes `com.acme.orders`, and the wizard offers it. The
  `MARLIN_PACKAGE_PREFIX` environment variable wins over the file, for CI. `marlin defaults` lists
  what's set; `marlin defaults unset <key>` removes it. It's not under `marlin config`, which shows
  the app's own configuration.
- **`com.example` is called out.** When `marlin new` falls back to it, the summary says it's a
  placeholder and names both fixes.

## Consequences
- Renaming is one command and one commit, checked by a build.
- Files outside the project that name the package, such as another service's code or a
  TypeScript client folder, aren't touched. The generated client doesn't name Java packages, and
  `marlin ts-client` rewrites it anyway.
- The IDE has to reload the project after the folders move.
