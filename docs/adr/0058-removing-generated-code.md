# 0058. Removing generated code

**Status:** accepted; built · **Date:** 2026-12-23

## Context
`marlin g` writes a class, its test and its registration in a module: `controllers`, `providers`,
or the parent module's `imports` for a module or resource. `marlin remove <capability>` takes out
what `marlin add` wrote, but nothing takes out what `marlin g` wrote. To drop a controller or a
whole feature, a developer deletes files by hand, then edits the module lists until the build
passes. NestJS has no command for this either. Developers still ask for one, and Marlin's CLI
already knows every registration it made.

Two things make it harder than removing a capability:

- **The class is the developer's code.** `marlin g` writes a starting point that's meant to be
  edited, so there's no fingerprint to compare. A capability's files are deleted only when
  unedited. A class the developer names on the command line is deleted whether edited or not.
- **Other code uses it.** A service is injected into controllers, and a resource's entity is used
  by other features. Deleting the class leaves code that doesn't compile.

There's also a small inconsistency: `marlin g test c OrdersController` accepts `c` for controller,
but `marlin g c orders` doesn't. Only `co` works there.

## Decision
- **`marlin remove <kind> <name>`, with the generator's kinds.**
  ```
  marlin remove res orders              # the orders feature package and its import
  marlin remove co OrdersController     # one controller and its test
  marlin remove s OrdersService         # one service and its test
  ```
  The kinds and short forms are `marlin g`'s: `m`, `co` (and `c`, see below), `s`, `repo`, `gu`,
  `va`, `itc`, `mi`, `en`, `enum`, `dto`, `ex`, `res`, `cl`, `ev`, `cons`, `grpc` and
  `grpc-client`. The name is the class name (`OrdersController`) or the name given to `marlin g`
  (`orders`). When several classes match, the command lists their paths and asks for `--path`.
- **Telling it apart from a capability.** `marlin remove redis cache` still removes capabilities.
  Code is removed when the first word is a kind and exactly one name follows it that isn't a
  capability. `grpc` is both a kind and a capability, so `marlin remove grpc` removes the
  capability, and `marlin remove grpc Stock` removes the `Stock` gRPC service. When the form is
  ambiguous, the error shows both commands.
- **What it takes out:**
  - the class, and the test `marlin g` wrote next to it in the test tree;
  - the class in every `@Module` list that names it (`controllers`, `providers`, `exports`,
    `imports`), with its import line. These lists are wiring, so editing them is the
    registration undone;
  - for `res` and `m`, the module's whole package, its tests, and the parent module's import.
    A package that holds another module, a nested feature, isn't removed. The command names that
    module and says to remove it first;
  - for `cl` and `grpc-client`, the `marlin.clients.<name>` or gRPC client settings and their
    `.env.example` line;
  - for `grpc`, the `.proto` file `marlin g grpc` wrote, when no other service in the app uses it.
    A `grpc-client` keeps its `.proto`, since another service owns that contract;
  - the generated `AGENTS.md` module list, refreshed as `marlin g` does.
- **What it keeps:**
  - migrations, including the one `marlin g res` wrote. Their tables may hold data, and an applied
    migration can't be unapplied. The command says so and prints the command for a new migration
    that drops the table (`marlin g migration drop_orders`), without writing it;
  - `marlin remove mig` and `marlin remove mongo-migration` are refused with that same advice;
  - capabilities that `marlin g` added along the way (`http-client`, `grpc`, `mongo`), which have
    their own `marlin remove <capability>`.
- **Code that still uses it stops the command.** Before changing anything, it searches
  `src/main` and `src/test` for every class it would delete: import lines and whole-word uses, in
  files outside what it deletes. It lists them by file and line, then stops:
  ```
  OrdersService is still used, so nothing was removed:
    billing/BillingService.java:14   private final OrdersService orders;
    billing/BillingService.java:3    import com.example.shop.orders.OrdersService;
  Change that code first, or pass --force to remove it anyway and fix these lines yourself.
  ```
  With `--force` it removes the class and leaves those lines unchanged. It never edits a method
  body, a constructor or a field in code that stays.
- **Safe to run, and easy to undo.**
  - It needs a clean git tree, like `marlin g`, so `git restore .` undoes it; `--force` skips
    that check too.
  - `--dry-run` prints every file it would delete and every line it would change.
  - When the deletions include files `marlin g` didn't write, such as a class the developer added
    to a feature package, it lists them and asks before deleting. `--yes` answers for scripts.
  - Afterwards it compiles the app (`./gradlew classes`) and reports whether it still builds.
    `--no-check` skips that step.
- **`c` becomes a short form for controller** in `marlin g`, `marlin remove` and `marlin g test`,
  which already accepts it. `co` keeps working.
- **One kind per command.** `marlin remove co A B` is refused. A command for several classes would
  make the "still used" check harder to read, and removing a feature is already one command with
  `res`.

## Consequences
- `marlin g` and `marlin remove` become a pair, as `marlin add` and `marlin remove` are, and a
  feature that's no longer wanted is gone in one reviewed commit.
- A developer can delete code they edited. The clean tree, the dry run, the prompt for files
  `marlin g` didn't write, and the compile check are what make that safe.
- The "still used" search is textual. A class reached only by its fully qualified name in a string
  isn't found, but the compile check after removal catches anything the search misses.
- A new `remove_code` path in the CLI shares `unregister` with capability removal. Every kind gets
  a test: what's deleted, what's unregistered, refusal when still used, `--force`, and nested
  modules. The e2e removes a generated controller, a service still in use (refused), and a whole
  resource, then builds.
- Docs: the CLI reference's "Add and remove" section, `marlin remove --help`, and the generated
  `AGENTS.md`, which tells agents to use `marlin remove` instead of deleting files by hand.

## As built (2026-12-23)
- `cli/src/remove_code.rs`. `marlin mcp` serves it as `marlin_remove_code`, which never forces
  past "still used" and, like `marlin_generate`, doesn't need a clean tree. `marlin remove` takes
  the code path when the first word is a kind and exactly one name follows that isn't a
  capability. A kind with no name, or with more than one, is refused with an example. `--path`,
  `--force`, `--yes` and `--no-check` are refused when removing capabilities.
- The class is found by file name under `src/main/java`: `<Name><suffix>.java`, the same suffix
  `marlin g` adds, so `orders` and `OrdersController` both find `OrdersController`. `res` and `m`
  try the name as given and its plural (`marlin g res customer` writes `CustomersModule`), and only
  count files with `@Module`.
- "Written by `marlin g`" for a package means the names `marlin g res` gives its classes. Every
  other file in the package or its test package is listed and needs `--yes` or a "y" at the
  prompt. Without a terminal and without `--yes`, nothing is removed.
- Client settings are found by the markers `marlin g` wrote (`marlin:client-<key>`,
  `marlin:grpc-client-<key>`), in every `application*.yml` and `.env.example`. That covers clients
  inside a removed package too.
- A "still used" refusal prints the lines and exits with status 1 (`stillUses` in `--json`). It
  isn't an error, since the command did its job. The compile check runs `./gradlew -q
  testClasses`, so test code that uses the class counts. Compiler errors make the command exit 1.
  If Gradle fails before compiling, such as an unresolved dependency, the command says the compile
  couldn't be checked and exits 0.
- `c` is now a short form for controller in `marlin g`, as it already was in `marlin g test`.
- Tests: 11 CLI tests generate code with `marlin g` in a scratch project, then remove it:
  - a controller, and a service still in use (refused, then forced);
  - a resource in all four layouts, with its migration kept;
  - files `marlin g` didn't write, and a nested module;
  - client settings, and a gRPC `.proto` kept while code uses it;
  - the root module and migrations refused, a shared name needing `--path`, and a dry run.
  The e2e creates an app with two resources. It checks a refused service removal, then removes a
  controller and a whole resource, checks that each still compiles, and builds the app.
