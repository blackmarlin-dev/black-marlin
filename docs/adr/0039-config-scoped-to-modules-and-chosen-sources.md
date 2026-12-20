# 0039. Config scoped to modules, and choosing where config comes from

**Status:** accepted; built · **Date:** 2026-12-20 · **Builds on:** [0024](0024-typed-config-live-values-and-secrets.md)

## Context
People coming from NestJS look for `ConfigModule` and `ConfigService`. Most of what they offer is
already in Marlin, under other names:

| NestJS | Marlin today |
| --- | --- |
| `ConfigModule.forRoot({ isGlobal: true })` | `Config` can be injected anywhere, with no module to import |
| `configService.get('db.host')`, `getOrThrow` | `config.get("db.host")`, `config.require("db.host")` |
| `registerAs('db', () => ({...}))` and `ConfigType<typeof db>` | `@Config("db") record DbConfig(...)`, checked at build time |
| `validationSchema` (Joi) or `validate` | validation annotations on the record; every mistake is reported at startup, all at once |
| `envFilePath`, `expandVariables` | `.env`, `.env.<profile>`, and `${VAR:default}` in YAML |
| `load: [yamlFactory]` | `application.yml`, `application-<profile>.yml`, and the same files in `./config/` |
| `cache: true` | records are read once; `Live<T>` for values that change while the app runs |

Three things are missing:

1. **Config scoped to a module.** `ConfigModule.forFeature(paymentsConfig)` makes a namespace
   available to one module. In Marlin every `@Config` record can be injected by any provider,
   so in a modular app nothing stops the orders module from reading the payments gateway's
   credentials.
2. **Choosing the sources.** NestJS can list `.env` files (`envFilePath: ['.env.local', '.env']`),
   turn them off (`ignoreEnvFile: true`, usual in containers) and load other files. Marlin
   always reads `.env` and `.env.<profile>`, and YAML only from the classpath and `./config/`.
   A file mounted at `/etc/payments/app.yml`, or one YAML file per module, can't be added.
3. **A typed read of one key.** `configService.get<number>('port')` converts the value; Marlin
   has `getInt`, `getDuration` and a few others, but not the full set of types records take.

## Decision
- **`@Module(config = ...)` scopes a record to a module:**
  ```java
  @Module(providers = PaymentsService.class, config = PaymentsConfig.class)
  public final class PaymentsModule {}
  ```
  Only the module's own providers and controllers can ask for `PaymentsConfig`. If it's also in
  the module's `exports`, modules that import `PaymentsModule` can ask for it too, as with
  providers. Anything else fails the build: "OrdersService asks for PaymentsConfig, which is
  scoped to PaymentsModule. Ask for it from a provider in PaymentsModule, or add it to
  PaymentsModule's exports and import PaymentsModule into OrdersModule."
  - A record that no module lists stays global, as now. Existing apps don't change.
  - A record listed by two modules fails the build: a record has one owner, and others import it.
  - `config` takes only `@Config` records, and `exports` accepts them.
  - Keys stay app-wide: `payments.gateway-url` is still `PAYMENTS_GATEWAY_URL`. Scoping controls
    who can inject the record, not what its keys are called. Prefixes must still be unique, so
    an environment variable always means one thing.
  - `marlin config`, `marlin explain` and the Dev UI's Typed config section show the owning
    module.
- **`marlin.config.env-files` lists the `.env` files:**
  ```yaml
  marlin:
    config:
      env-files: [.env, .env.local, ".env.{profile}"]   # later files win
  ```
  The default is `[.env, ".env.{profile}"]`, which matches today. `{profile}` repeats the entry
  for each active profile, in order. `[]` reads no `.env` file. In `application-prod.yml` this
  turns `.env` off in production. Files that don't exist are skipped, as now.
- **`marlin.config.import` adds YAML files:**
  ```yaml
  marlin:
    config:
      import:
        - config/payments.yml                 # relative to the working directory
        - classpath:orders.yml
        - optional:/etc/payments/app.yml      # skipped when missing
        - "optional:config/payments-{profile}.yml"
  ```
  - Imported files sit between the profile files and secrets, in the listed order, so they
    override `application.yml` and the profile files. Environment variables and flags still win.
  - A missing file without `optional:` stops startup and names the path and the `optional:` fix.
  - Imports are read from `application.yml`, profile files, environment variables
    (`MARLIN_CONFIG_IMPORT`) and flags. An imported file can't import more files: one level keeps
    the order clear.
  - `marlin config` names each file as a value's source, as it does for the others.
  - This also gives each module its own file, `config/payments.yml`, if a team wants one.
- **`config.get(key, Type.class)`** converts with the same rules as record components, for code
  that reads one key: `config.get("payments.timeout", Duration.class)` returns an
  `Optional<Duration>`, and `config.require("payments.retries", Integer.class)` returns the value
  or fails naming the key. Records are still the advice, because their keys are checked.
- **The guide gets "Coming from NestJS"**, with the table above and the new parts.

## Consequences
- Modular apps can keep credentials inside the module that uses them, and the build enforces it.
- Production can ignore `.env` files by configuration, and mounted files can be added without
  code.
- `@Module` gains one attribute. The processor checks one more rule, with a failing-build test
  for each of its errors.
- Imported files make the source of a value harder to guess, which is why `marlin config` and
  the Dev UI show each value's source.

## Not doing
- A `ConfigService` class or a `ConfigModule` to import: `Config` and records already do the
  job, and a second name for the same thing would split the docs.
- Factories that compute config (`load: [() => ({...})]`): a record's compact constructor, or
  an `@Provides` method that builds a value from a record, does this in plain Java.
- Turning environment variables off (NestJS's `ignoreEnvVars`, deprecated there too): they're
  how platforms pass settings and secrets.
- Keys namespaced per module: two modules with a `timeout` key would need different
  environment variable names anyway, so prefixes stay unique and visible.
- Other formats (`.properties`, JSON, TOML): YAML and `.env` cover what people asked for.

## Phases
- **C1:** `@Module(config)` scoping, exports and the processor checks, plus the owner in
  `marlin config`, `marlin explain` and the Dev UI.
- **C2:** `marlin.config.env-files`, `marlin.config.import`, `config.get(key, Type)`, and the
  guide's "Coming from NestJS" section.

## As built (C1)
- The processor learns each record's owner from every `@Module(config = ...)` in the round before
  it writes readers, so the generated reader returns it from `ConfigReader.module()`, and the
  metadata's `config` entries and module entries carry it.
- A record owned by a module from a library is found through the imported module's `config`.
- The error for a record listed in `providers` now also offers `config`.
- When there are two owners, the first by name keeps the record and the other module gets the
  error.

## As built (C2)
- `marlin.config.env-files` and `marlin.config.import` are read from flags, environment
  variables and the YAML files read so far. `.env` can't set them, since it's read after them.
- Lists now replace across files. Before, a profile's `currencies: [NGN]` overwrote only item 0
  of a longer base list and left the rest, and `[]` set nothing. Now a later file's list replaces
  the earlier list, and `[]` is an empty value. This changes how lists merge for every key, not
  only these two.
- The CLI's YAML reader now reads flow lists (`[a, b]`, `[]`) as the runtime does, so
  `marlin config` and `marlin config check` agree with the app about them.
- `config.get(key, Type.class)` uses `ConfigType.of(Class)`, the converters record components
  use. A class it can't convert to fails naming the ones it can.
