---
title: The marlin CLI
---

# The marlin CLI

`marlin` creates Black Marlin apps, generates and removes code, adds capabilities such as
Postgres or Kafka, runs the app in dev mode, and explains what the build knows: routes, modules,
topics, config and access. It reads the same metadata the processor writes, so what it says
about an app is what the app does.

Use it for every change it has a command for, rather than editing build files and modules by
hand: what it adds, it can also remove. Gradle still builds the app, so `./gradlew` works
wherever `marlin` isn't installed, such as in CI.

## Quick start

[Getting started](../introduction/getting-started.md) installs it (Homebrew, a script, or
`cargo install marlin-cli`). Then:

```bash
marlin new shop --style modules  # or `marlin new` for a wizard
cd shop
marlin dev                       # port 6275, restarts on change
marlin g res orders              # a CRUD feature, with tests
marlin add postgres              # dependency, config, module
marlin routes                    # routes and who may call them
marlin test
```

`marlin routes`, its first columns:

```text
METHOD  PATH          ACCESS              HANDLER
GET     /hello        PUBLIC              HelloController.hello
GET     /orders       role ORDER_MANAGER  OrdersController.list
GET     /orders/{id}  role ORDER_MANAGER  OrdersController.find
POST    /orders       role ORDER_MANAGER  OrdersController.create
```

Every command takes `--json` for machine-readable output, and `--project <dir>` to work on a
project other than the nearest folder upwards with a `marlin.yml`.

## Commands

### Create and change code

| Command | What it does |
| --- | --- |
| `marlin new [name]` | Create a project; a wizard without a name. `--ci github\|gitlab` adds a pipeline, `--no-docker` leaves out the Dockerfile, `--auth-default` (with `--features security`) makes [signed-in callers the default](../security/access-rules.md#signed-in-by-default). `--workspace [--apps a,b]` creates a [workspace](../fundamentals/workspaces.md) |
| `marlin g <kind> <name>` | Generate code and register it in its module; [the kinds](#generate). `marlin g test` [writes tests](#writing-tests) for code you have |
| `marlin add <capability>...` | Add capabilities, several at once: `marlin add redis queue cache` ([add and remove](#add-and-remove)) |
| `marlin remove <capability>...` | Take a capability out again; `marlin remove <kind> <name>` [removes generated code](#removing-generated-code) |
| `marlin add docker` / `kubernetes` / `github-actions` / `gitlab-ci` | Deployment files from the services the app uses ([deployment](../deployment/overview.md)); at a workspace's root, files for every app |
| `marlin add deployment` | Makes the pipeline deploy: `develop` to dev, `staging` to staging, `main` to prod after approval; `--flow trunk` deploys main to staging and `v*` tags to prod ([deployments](../deployment/pipelines.md#deployments)) |
| `marlin add gateway --routes-to all` | In a workspace: a [gateway](../microservices/gateway.md#routes-from-your-apps) with routes written from the other apps' paths and access; `--routes-to orders,billing` for some |
| `marlin add publish` | In a workspace library: Maven publishing ([publish a library](../fundamentals/workspaces.md#publish-a-library)) |
| `marlin scaffold --from <contract>` | Controllers, records, data resources and service stubs from an OpenAPI contract ([OpenAPI](../apis/openapi.md#scaffold-the-backend)) |
| `marlin package <new.package>` | [Rename the base package](#renaming-the-base-package) |

Capabilities: postgres, [mongo](../data/mongodb.md), redis, [cache](../data/caching.md),
security, access, accounts, [mfa](../security/second-factors.md),
[otp](../security/one-time-codes.md), [oauth2](../security/social-sign-in.md),
[devices and network](../security/devices-and-networks.md),
[webhooks](../techniques/webhooks.md), [flags](../techniques/feature-flags.md),
[money](../techniques/money.md), cors,
http-client, [kafka](../microservices/kafka.md), [grpc](../microservices/grpc.md),
[consul](../microservices/service-discovery.md#consul), [scheduler](../techniques/scheduler.md),
[queue](../techniques/queues.md), [locks](../techniques/locks.md),
[storage](../techniques/files.md#storage), [template and handlebars](../techniques/templates.md),
[mail](../techniques/mail.md), [secrets](../overview/configuration.md#secrets),
[ops](../techniques/ops.md), [openapi](../apis/openapi.md), [ai](../ai/agentic.md),
[websockets](../techniques/websockets.md), dev-ui, native and format.

### Run and build

| Command | What it does |
| --- | --- |
| `marlin dev` | `marlin start dev --watch`, with keys: `r` restart, `o` Dev UI, `d` API docs, `h` help, `q` quit ([dev mode](../fundamentals/dev-mode.md)). In a folder of services or a workspace, runs them all |
| `marlin start [profiles] [-w]` | Build and run with profiles, such as `marlin start prod,eu`; `-w` restarts on change |
| `marlin build [--native]` | A distribution in `build/install`, or a native executable |
| `marlin test [--coverage]`, `lint`, `format`, `clean` | The Gradle tasks; at a workspace's root they cover every project |

### Look inside the app

| Command | What it does |
| --- | --- |
| `marlin routes` | Every route, who may call it, its handler, guards, interceptors and what its declared exceptions answer; gRPC rpcs as `GRPC` rows |
| `marlin graph [--format mermaid]` | The module graph as a tree, from the root module down; in a workspace, every app's |
| `marlin explain <module>` | What a module owns, exports, imports and serves, and who imports it |
| `marlin topics` | The Kafka topics, each with its event, key and consumers ([Kafka](../microservices/kafka.md#seeing-it)) |
| `marlin services [--graph]` | The services in this folder: each one's dev port and what its clients call |
| `marlin security lock` / `diff [--against <ref>]` | Record route and rpc access in `access.lock.json`; fail when one became more open |
| `marlin doctor` | The JDK, the build, config, `.env` safety and metadata freshness |

### Data, APIs and contracts

| Command | What it does |
| --- | --- |
| `marlin db sync [--image <image>]` | Apply the migrations to a throwaway Postgres in Docker and write `db/schema.json`, which the build checks entities and `@Query` SQL against ([schema checks](../data/schema-checks.md)) |
| `marlin seed [--count N] [--only t,u] [--tenant id]` | Fill the dev database with made-up rows from the `@Table` records; refuses the prod profile ([seeding](../data/seeding.md)) |
| `marlin ts-client [--out f] [--from url] [--package name] [--check]` | A typed TypeScript client for a frontend ([TypeScript client](../apis/typescript-client.md)) |
| `marlin contract prompt` / `lint <file>` | Rules for writing an OpenAPI contract, and a check of one ([OpenAPI](../apis/openapi.md#write-and-lint-the-contract)) |
| `marlin contract check [service]` | This app's clients against the services they call, its routes against the apps that call it, events and gRPC too; `--requested <file>` against the frontend's contract ([between services](../techniques/http-client.md#contracts-between-services)) |
| `marlin contracts init` / `publish` | A shared contracts repository, and publishing to it ([OpenAPI](../apis/openapi.md#share-contracts-in-a-git-repository)) |

### Config, secrets and operations

| Command | What it does |
| --- | --- |
| `marlin config [profile]` | The effective config with where each value came from, and each `@Config` record's keys |
| `marlin config check [--profile p] [--strict]` | Unknown keys and values that don't convert; `--strict` also starts the app in check-only mode ([checking other profiles](../overview/configuration.md#checking-other-profiles)) |
| `marlin secrets init\|set\|list\|remove\|add-recipient --profile p` | Secrets in git, encrypted with age ([secrets](../overview/configuration.md#secrets)); `set <key> --generate` stores 32 random bytes |
| `marlin ops profile [--url u] [--seconds 30]` | Record a profile on a running app and print the hottest methods ([ops](../techniques/ops.md#from-the-terminal)) |
| `marlin java` / `java install` / `java use 25` | The Java Gradle and your IDE will use; install Java 25 through SDKMAN, Homebrew or winget; pin it for a project ([install Java](../introduction/getting-started.md#install-java)) |
| `marlin defaults [set\|unset <key>]` | Choices saved on this machine: `package-prefix` and `theme` |
| `marlin mcp` | An MCP server over stdio, so coding agents can call these commands ([coding agents](../ai/coding-agents.md)) |
| `marlin completions <shell>` | Print a completion script for marlin itself (`bash`, `zsh`, `fish` or `powershell`): `marlin completions zsh > ~/.zfunc/_marlin`, `marlin completions bash > ~/.local/share/bash-completion/completions/marlin`, `marlin completions fish > ~/.config/fish/completions/marlin.fish`; for PowerShell, save the output and dot-source it from your profile. Restart your shell afterwards |

## Add and remove

`marlin add` tags every line it writes with `// marlin:<capability>` or wraps it in
`# marlin:<capability>:start/end` markers, so `marlin remove` takes out exactly what was added.
YAML keys go inside the sections the file already has: a `db:` block lands under your existing
`db:`, never as a second one.

The files `marlin add` creates, such as `redis/RedisModule.java` or a template, are recorded in
`.marlin/generated.json` with a fingerprint of what was written. Commit it, so a teammate's
`marlin remove` knows them too. `marlin remove <capability>`:

- takes its lines and blocks out of `build.gradle.kts`, the `application*.yml` files and
  `.env.example`;
- deletes the files it created that are still as written, and takes their modules out of
  `AppModule`'s imports;
- keeps a file you've edited, and a file that code you keep still uses, and says which;
- refreshes `compose.yaml` and `k8s/` for the services the app still uses, except files you've
  edited (`compose.yaml` goes when no service is left);
- keeps migrations, since their tables may hold data, and says so;
- lists, by file and line, your code that still uses the capability and won't compile until you
  change it. Your own code is never deleted.

`marlin remove <capability> --dry-run` shows all of it first. For apps from before the record, a
file counts as unedited when it's exactly what this CLI's `marlin add` would write.

Running `marlin add` again is safe. Lines already in `build.gradle.kts`, tagged or written by
hand, are kept, and anything a newer CLI adds to the capability is filled in. After you upgrade
the CLI, run `marlin add <capability>` again to pick up new pieces.

### Removing generated code

`marlin remove` with a [generator kind](#generate) and a name takes out what `marlin g` wrote:

```bash
marlin remove co OrdersController  # the controller, its test, its entry in the module
marlin remove s OrdersService      # the service, its test, its providers/exports entries
marlin remove res customers        # the customers package, its tests, AppModule's import
```

The name is the class name or the name you gave `marlin g`. When two classes share it, add
`--path` with the package. `marlin remove`:

- deletes the class and the test `marlin g` wrote for it, edited or not;
- takes the class out of every `@Module` list that names it (`imports`, `controllers`,
  `providers`, `exports`), with its import line;
- for `res` and `m`, deletes the module's whole package and its tests. It asks first about files
  `marlin g` didn't write there (`--yes` answers for scripts), and refuses when the package holds
  another module, naming it;
- for `cl` and `grpc-client`, takes out the client's settings in `application.yml` and
  `.env.example`. For `grpc`, it deletes the `.proto` file `marlin g grpc` wrote, unless other
  code uses its classes. A `grpc-client` keeps its `.proto`, since another service owns it;
- keeps migrations, including the one `marlin g res` wrote, and prints the command for a
  migration that drops the table. `marlin remove mig` is refused for the same reason;
- compiles the app afterwards and says whether it still compiles (`--no-check` skips that).

`--force` removes a class that code you keep still uses, and leaves those lines for you; code
that stays is never edited. Like `marlin g`, `marlin remove` needs a clean git tree, so
`git restore .` undoes it. `grpc` is both a kind and a capability: `marlin remove grpc` removes
the capability, and `marlin remove grpc Greeter` removes that service.

## Generate

| Kind | Aliases | Registered in the module's |
| --- | --- | --- |
| module | `m`, `mo` | `imports` |
| controller | `co`, `c` | `controllers` (with a test) |
| service | `s` | `providers` (with a test) |
| repository | `repo` | `providers` |
| guard | `gu` | `providers` |
| validator | `va` | `providers` |
| interceptor | `itc` | `providers`; apply it with `@UseInterceptors`, or to every route with `.useInterceptor(...)` in Main |
| middleware | `mi` | register with `.use(...)` in Main |
| seed | `seeder` | `providers` of `seed/SeedModule`, which the first seeder creates; [seeding](../data/seeding.md#seeders) |
| entity, enum, dto, exception | `en`, `enum`, `dto`, `ex` | —; entity, dto and enum take fields: `marlin g entity wallet balance:decimal` ([records from fields](records-from-fields.md)) |
| config | `cfg` | —; a `@Config` record from fields, such as `timeout:duration=10s` |
| mapper | `map` | `providers`; a `@Mapper` interface for two records that exist, both ways, with a test: `marlin g mapper order --from Order --to OrderView` ([mappers](../techniques/mappers.md)) |
| field | — | adds fields to a record and drafts the `ALTER TABLE` migration; `marlin remove field` takes them out ([records from fields](records-from-fields.md#changing-a-record)) |
| migration | `mig` | `db/migration/V<n>__name.sql`, drafted from the `@Table` records when the project has `db/schema.json` (`--empty` to skip); `--list-undeclared` lists indexes no `@Index` or `@Unique` declares |
| mongo-migration | — | `migrations/V<n>Name.java`, a numbered `@Migration` class that runs before the app listens; adds `marlin-mongo` if needed |
| resource | `res` | the whole CRUD feature, imported by the parent module |
| client | `cl` | an `@HttpClient` interface, its `marlin.clients.<name>` settings and a test ([calling other services](../techniques/http-client.md)) |
| event, consumer | — | an `@Event` record, and a `@Consumer` with its test ([Kafka](../microservices/kafka.md)) |
| grpc, grpc-client | — | a `.proto`, its `@GrpcService` and a test; a `@GrpcClient` for another service ([gRPC](../microservices/grpc.md)) |
| test | `test c`, `test s`, `test res` | tests for a class that exists; see [writing tests](#writing-tests) |
| builder, with | — | edits a record: `@Builder`, or `@With` with `implements <Record>With`; `--with` does both ([builders and withers](../fundamentals/builders-and-withers.md)) |
| app | — | in a workspace: a new app in `apps/<name>` |
| library | `lib` | in a workspace: a new library in `libs/<name>`; `--into orders,billing` makes those apps use it ([workspaces](../fundamentals/workspaces.md)) |

Generators never overwrite files, and refuse to run on a dirty git tree unless you pass
`--force`. `--dry-run` shows the plan.

## Writing tests

`marlin g test` writes tests for code you already have, from what the build knows about it:

```bash
marlin g test c OrdersController     # each route of the controller
marlin g test s OrdersService        # each public method of the service
marlin g test res OrdersModule       # the module's controllers and services
marlin g test OrdersController       # the kind found from the name
```

For each route it writes:

- **Success:** the request an allowed caller makes, with a valid body, answering the route's
  status. The caller has the roles and permissions the route needs, and an `@Idempotent` route
  gets its `Idempotency-Key`.
- **Validation:** one test per constraint on the body, query and header parameters: the valid
  request with one field missing, empty, too long, not an email, or out of range, answered with
  400 and the field named in the problem.
- **Access:** 401 without credentials, and 403 for a signed-in caller without the roles or
  permissions.

A route like `GET /orders/{id}` needs an order that exists. When the controller has a `POST` on
`/orders` that returns a record with an `id`, the test creates one first and uses it. A service
method that takes an id does the same with the service's own `create...` method. Two of the
tests written for the `OrdersController` on the [OpenAPI page](../apis/openapi.md#quick-start),
with lines wrapped:

```java
@Test
void findAnswers200(TestClient client) {
    Order created = client.as(TestUser.of("test-user").roles("ORDER_MANAGER"))
        .withHeader("Idempotency-Key", UUID.randomUUID().toString())
        .post("/orders", validCreateOrder()).json(Order.class);
    TestResponse response = client.as(TestUser.of("test-user").roles("ORDER_MANAGER"))
        .get("/orders/" + created.id());
    assertEquals(200, response.status(), response.body());
    assertNotNull(response.json(Order.class));
}

@Test
void createRejectsAMissingName(TestClient client) {
    Map<String, Object> body = validCreateOrder();
    body.remove("name");
    TestResponse response = client.as(TestUser.of("test-user").roles("ORDER_MANAGER"))
        .withHeader("Idempotency-Key", UUID.randomUUID().toString())
        .post("/orders", body);
    assertEquals(400, response.status(), response.body());
    assertTrue(response.body().contains("\"field\":\"name\""), response.body());
}
```

Valid values come from each field's type and constraints. Text and email addresses include
`System.nanoTime()`, so rows the tests create don't collide on unique columns.

Service tests are scaffolds: they call each method with example arguments and check the result
isn't null. The generator doesn't know what the method should return, so add those assertions
yourself.

A test that needs something the generator can't see starts `@Disabled`, with the reason, and
the command lists it:

- an id with nothing that creates one;
- a `@Permission(rule = ...)`, which decides with data;
- a role or permission group kept in the database;
- a `@Pattern` field, since no value can be made to match an arbitrary pattern.

Run the command again after adding a route or a method: an existing test class keeps every
method it has, and only the missing tests are added, with their imports. Changed routes keep
their old tests; update those yourself. `--dry-run` lists what would be added. Unlike the other
kinds, `marlin g test` doesn't need a clean git tree: it never changes a method that's already
there. When the sources are newer than the last build, it compiles the app first.

## Where files go

Paths are packages counted from the base package in `marlin.yml`. Dots and slashes mean the same.

- `-p user.service`: the `user/service/` folder.
- `-p user`: the `user` folder nearest the base package. Several at the same depth is an error
  that lists them (a prompt in a terminal); none creates it.
- No `-p`: inside `src/main/java/...`, the current package; otherwise a folder named after the
  item (`marlin g s users` writes `users/service/UsersService.java` in the layer layout).
- The project's layout then adds its folder for the kind, unless the path already ends in it:
  `-p payments` and `-p payments.service` both write `payments/service/RefundsService.java`.
- `--flat` writes exactly where `-p` (or the current package) points, with no new folders.
- `--log` gives each class that does work (controller, service, repository, guard, interceptor,
  middleware, validator) an SLF4J logger, `log`. See
  [writing logs](../techniques/logging.md#writing-logs).
- The item is registered in the nearest module up the folder tree, else `AppModule`.
- Names follow Java conventions: `user-service` becomes the package `userservice` and the class
  `UserServiceModule`.

## Renaming the base package

`marlin new` puts the app under `com.example.<name>` unless you pass `--package` or set a prefix
with `marlin defaults set package-prefix com.acme` (`MARLIN_PACKAGE_PREFIX` wins over it, for CI).
To move an existing app:

```bash
marlin package com.acme.payments --dry-run   # lists what would move and change
marlin package com.acme.payments
```

It moves everything under `src/main/java/<old>` and `src/test/java/<old>`, keeping sub-packages,
and rewrites the old package wherever it appears as a whole name: `package` and `import` lines,
`group` and `mainClass` in `build.gradle.kts`, `base-package` in `marlin.yml`, logger names in
`application.yml`, `AGENTS.md` and other text files. `com.example.paymentsapi` stays as it is
when you rename `com.example.payments`. It never opens `.env` or the encrypted `secrets-*.yml`
files, and skips `build`, `.git` and `node_modules`.

It then runs `gradle clean compileJava compileTestJava` (skip that with `--no-build`). It needs a
clean git tree so `git` can undo the whole rename; `--force` runs anyway. Reload the project in
your IDE afterwards.

## Project layouts

`marlin new <name> --arch <key>` chooses how each feature package is organised and saves it in
`marlin.yml` as `architecture: <key>`. `marlin g` and `marlin add` follow it from then on:
`marlin add accounts` puts `AccountsController` in `accounts/controller/` in the layer layout.
Marlin never moves existing files, so changing the key only affects files generated afterwards.

Here is `marlin g res payments` in each layout. The module stays at
`payments/PaymentsModule.java`.

| Class | `layer` (default) | `feature` | `hexagonal` (`hexa`) | `modular` (`mod`) |
| --- | --- | --- | --- | --- |
| `PaymentsController` | `controller/` | `payments/` | `adapter/web/` | `internal/` |
| `PaymentsService` | `service/` | `payments/` | `application/` | `api/` |
| `PaymentsRepository` | `repository/` | `payments/` | `domain/` (port interface) | `internal/` |
| `Create/UpdatePaymentRequest` | `dto/` | `payments/` | `adapter/web/` | `api/` |
| `Payment` | `entity/` | `payments/` | `domain/` | `api/` |
| `PaymentNotFoundException` | `exception/` | `payments/` | `application/` | `api/` |
| Enums (`marlin g enum`) | `enums/` | `payments/` | `domain/` | `api/` |
| HTTP clients (`marlin g client`) | `client/` | `payments/` | `adapter/http/` | `internal/` |

- **hexagonal** adds `adapter/persistence/InMemoryPaymentsRepository`, which implements the
  `PaymentsRepository` port. The service asks for the port, the module provides the adapter, and
  the build binds them. The service takes plain values, so it doesn't depend on the web DTOs.
- **modular**: other modules import `PaymentsModule` and inject what it exports. The build fails
  if a module exports a class from its `internal` package, or another module lists one:

  ```text
  PaymentsModule exports PaymentsRepository from its internal package. Move
  PaymentsRepository to the module's api package, or remove it from exports.
  ```

Projects created before `--arch` existed have no `architecture` key and keep the flat `feature`
layout. `marlin doctor` suggests adding the key.

## Configuration

`marlin.yml`, at the project's root, is read by the CLI and never by the app:

```yaml
name: orders
base-package: com.example.orders
style: modules
architecture: layer        # layer, feature, hexagonal or modular
framework-version: 0.1.0
ts-client:
  out: ../web/src/api.ts   # where `marlin ts-client` writes, kept current by `marlin dev`
```

Other commands add their own keys: `services` and `consumers` for
[contracts between services](../techniques/http-client.md#contracts-between-services),
`contracts.repository` for [shared contracts](../apis/openapi.md#share-contracts-in-a-git-repository),
and `deploy` for [deployments](../deployment/pipelines.md#deployments).

On this machine, `marlin defaults set <key> <value>` keeps `package-prefix` for `marlin new` and
`theme` for colours.

In a terminal, output is in colour, using the same colours as the code on this site: Dracula on
a dark background, GitHub on a light one. Completed steps start with ✓, warnings with ! and
errors with ✗, so colour is never the only signal.

| Setting | What it does |
| --- | --- |
| `marlin defaults set theme light` (or `dark`), `MARLIN_THEME` | Choose the colours instead of asking the terminal for its background |
| `--color never`, `NO_COLOR=1` | No colour |
| `--color always`, `CLICOLOR_FORCE=1` | Colour even when output goes to a file or a pipe |
| `--json` | Machine-readable output, always without colour |
| `--project <dir>` | Another project; in a workspace, `--project orders,billing` or `all` for `add`, `remove`, `dev`, `build`, `test`, `lint` and `clean` |

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| start.spring.io, or `spring init` | `nest new` | `marlin new` |
| IDE templates | `nest g resource orders` | `marlin g res orders` |
| A starter added to the build by hand, then configured | `npm i`, then importing the module | `marlin add redis`: the dependency, its config and a module; `marlin add docker` for compose |
| Removed by hand | Removed by hand | `marlin remove redis` |
| `./gradlew bootRun` with DevTools | `nest start --watch` | `marlin dev` |
| Actuator's `/actuator/mappings` | Third-party packages | `marlin routes`, from the build |
| — | — | `marlin g test`, `marlin explain`, `marlin doctor` |

## When it fails

**Outside a project:**

```text
error: no marlin.yml found in /private/tmp or any folder above it. Run this inside a Black
Marlin project, pass --project <dir>, or create one with `marlin new`.
```

**Uncommitted changes**, for `marlin g`, `remove` and `package`, so the change is easy to review
and `git restore .` undoes it:

```text
error: the git working tree has uncommitted changes. Commit or stash them so this change
is easy to review, or pass --force.
```

**A capability that doesn't exist:**

```text
error: unknown capability 'mongodb'. Did you mean mongo? Available: mongo, postgres, ...
```

**Code you keep still uses what `marlin remove` would delete.** Nothing is removed:

```text
OrdersService is still used, so nothing was removed:
  src/main/java/com/example/shop/orders/controller/OrdersController.java:24
    private final OrdersService service;
Change that code first, or pass --force to remove it anyway and fix these lines yourself.
```

## Related pages

- [Getting started](../introduction/getting-started.md): installing `marlin` and Java
- [Generating records from fields](records-from-fields.md): `marlin g entity` with a field list
- [Dev mode](../fundamentals/dev-mode.md): what `marlin dev` does
- [Workspaces](../fundamentals/workspaces.md): several apps and libraries in one repository
- [Coding agents](../ai/coding-agents.md): `marlin mcp`
