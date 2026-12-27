---
title: The marlin CLI
---

# The marlin CLI

Every command takes `--json` for machine-readable output and `--project <dir>`, such as `--project apps/orders` in a [workspace](../fundamentals/workspaces.md). In a workspace, `--project orders` finds `apps/orders`, and `marlin add`, `remove`, `dev`, `build`, `test`, `lint` and `clean` also take several (`--project orders,billing`) or every app (`--project all`).

In a terminal, output is in colour, using the same colours as the code on this site: Dracula on a
dark background, GitHub on a light one. Completed steps start with ✓, warnings with ! and errors
with ✗, so the colour is never the only signal. marlin asks the terminal for its background
colour; to choose yourself, set `marlin defaults set theme light` (or `dark`), or `MARLIN_THEME`.
`--color never` (or `NO_COLOR=1`) turns colour off, and `--color always` (or `CLICOLOR_FORCE=1`)
keeps it on when output goes to a file or a pipe. Without either, piped output and `--json` stay
plain text.

| Command | What it does |
| --- | --- |
| `marlin new [name]` | Create a project; a wizard without a name. `--ci github\|gitlab` adds a pipeline, `--no-docker` leaves out the Dockerfile, `--auth-default` (with `--features security`) makes [signed-in callers the default](../security/access-rules.md#signed-in-by-default). `--workspace [--apps a,b]` creates a [workspace](../fundamentals/workspaces.md) for several apps and their libraries |
| `marlin g <kind> <name>` | Generate code and register it. `marlin g client <name>` writes an `@HttpClient` interface, its `marlin.clients.<name>` settings and a test ([calling other services](../techniques/http-client.md)); `marlin g event <name> [--topic t]` an `@Event` record and `marlin g consumer <name> --event <Event>` a `@Consumer` and its test ([Kafka events](../microservices/kafka.md)); `marlin g grpc <name>` a `.proto` file, its `@GrpcService` class and a test, and `marlin g grpc-client <name> --proto <file>` a `@GrpcClient` for another service ([gRPC](../microservices/grpc.md)) |
| `marlin add <capability>...` / `remove` | Several at once, in order: `marlin add redis queue cache` or `redis,queue,cache`. `marlin remove <kind> <name>` [removes generated code](#removing-generated-code). Capabilities: postgres, redis, [kafka](../microservices/kafka.md), [grpc](../microservices/grpc.md), [consul](../microservices/service-discovery.md#consul), [cache](../data/caching.md), security, access, accounts, [mfa](../security/second-factors.md), [otp](../security/one-time-codes.md), [oauth2](../security/social-sign-in.md), cors, http-client, [scheduler](../techniques/scheduler.md), [queue](../techniques/queues.md), [locks](../techniques/locks.md), [storage](../techniques/files.md#storage), [template, handlebars](../techniques/templates.md), [mail](../techniques/mail.md), [secrets](../overview/configuration.md#secrets), [ops](../techniques/ops.md), openapi, ai, dev-ui, native, format |
| `marlin add docker` / `kubernetes` / `github-actions` / `gitlab-ci` | Deployment files from the services the app uses; [deployment](../deployment/overview.md). At a workspace's root, a Dockerfile and Kubernetes files for every app, [one `compose.yaml`](../fundamentals/workspaces.md#docker-images-and-kubernetes) and [one pipeline](../fundamentals/workspaces.md#one-pipeline-for-the-workspace) that publishes an image per app. `marlin remove docker` (and the others) deletes the files again, keeping those you've edited |
| `marlin add deployment` | Makes the pipeline deploy: `develop` to dev, `staging` to staging, `main` to prod after approval. `--dev-branch`, `--staging-branch` and `--prod-branch` rename them; `--flow trunk` deploys main to staging and `v*` tags to prod; [deployments](../deployment/pipelines.md#deployments). `marlin remove deployment` stops it |
| `marlin add publish` | In a workspace library: Maven publishing, so other repositories can use it; `marlin remove publish` takes it out ([publish a library](../fundamentals/workspaces.md#publish-a-library)) |
| `marlin start [profile] [-w]` | Build and run with profiles; `-w` restarts on change |
| `marlin dev` | `marlin start dev --watch`, with keys: `r` restart, `o` Dev UI, `d` API docs, `h` help, `q` quit ([dev mode](../fundamentals/dev-mode.md)). In a folder of services or at a [workspace](../fundamentals/workspaces.md#run-commands)'s root, runs them all; `--project apps/a,apps/b` runs some ([several services](../microservices/service-discovery.md#several-services-on-one-machine)) |
| `marlin build [--native]` | Distribution in `build/install`, or a native executable |
| `marlin test [--coverage]`, `lint`, `format`, `clean` | Gradle tasks. `build`, `test`, `lint` and `clean` at a workspace's root cover every project |
| `marlin package <new.package> [--dry-run]` | Rename the base package: folders, `package` and `import` lines, Gradle, `marlin.yml` and config, then compile ([renaming the base package](#renaming-the-base-package)) |
| `marlin defaults [set\|unset <key>]` | Choices saved on this machine: `package-prefix` for `marlin new`, and `theme` (dark or light) for the CLI's colours |
| `marlin routes` | Every route, who may call it, handler and guards, and what its declared exceptions answer ([errors](../overview/errors.md#where-the-answers-show)); gRPC rpcs as `GRPC` rows ([gRPC](../microservices/grpc.md#seeing-it)) |
| `marlin seed [--count N] [--seed N] [--only t,u] [--skip t] [--tenant id] [--no-rows] [--profile p]` | Fill the dev database with made-up rows from the `@Table` records, after the app's seeders (`marlin g seed <name>`); refuses the prod profile ([seeding](../data/seeding.md)) |
| `marlin db sync [--image <image>]` | Apply the migrations to a throwaway Postgres in Docker, have it check every `@Query`, and write `db/schema.json` (tables, columns, keys and indexes), which the build checks entities, `@Index` and `@Unique`, and queries against |
| `marlin ts-client [--out FILE.ts\|DIR] [--from URL\|FILE] [--token-env VAR] [--package NAME [--version V]] [--check]` | Write a typed TypeScript client for the routes into a frontend, as one file or a folder; `--from` reads the API from a running app or a contract file instead of this project; `--package` writes an npm package (JavaScript and declarations) into `--out` for CI to publish; `--check` exits 1 when it's out of date ([frontend client](../apis/typescript-client.md)) |
| `marlin services [--graph]` | The services in this folder (or beside this project): each one's dev port and what its clients call; `--graph` prints a Mermaid flowchart |
| `marlin contract prompt` / `lint <file>` | Print OpenAPI 3.1 authoring guidance, or check a contract before scaffolding |
| `marlin contract check [service]` | Compare this app's `@HttpClient` calls with the services it calls, its routes with the apps that call it, the Kafka events it consumes with the services that publish them, and its gRPC clients' `.proto` copies with the services that serve them; `--requested <file\|repo#api>` compares this app with the frontend's requested API ([API contracts](../apis/openapi.md), [contracts between services](../techniques/http-client.md#contracts-between-services), [events](../microservices/kafka.md#seeing-it), [gRPC](../microservices/grpc.md#checking-the-contract)) |
| `marlin scaffold --from <OpenAPI-file> [--dry-run]` | Create controllers, records, data resources and service stubs from an OpenAPI 3.1 contract ([API contracts](../apis/openapi.md)) |
| `marlin contracts init` / `publish` | Initialize a shared contracts Git repository, or publish this app's OpenAPI and TypeScript client to it ([API contracts](../apis/openapi.md)) |
| `marlin topics` | The Kafka topics, with each one's event, key and consumers; in a folder of services or a workspace, every topic with who declares and who consumes it ([Kafka](../microservices/kafka.md#seeing-it)) |
| `marlin security lock` / `diff [--against <ref>]` | Record route and gRPC rpc access in `access.lock.json`; fail when one became more open |
| `marlin graph [--format mermaid]` | The module graph |
| `marlin explain <module>` | What a module owns, exports, imports and serves, and who imports it |
| `marlin doctor` | JDK, build, config, `.env` safety, metadata freshness |
| `marlin java` / `java install [25] [--with sdkman\|brew\|winget] [--yes]` / `java use 25 [--global]` | The Java Gradle and your IDE will use, and whether it's new enough; install Java 25 (Temurin) through SDKMAN, Homebrew or winget, offering SDKMAN when there's none; pin a version for the project in `.sdkmanrc`, or make it the default everywhere ([install Java](../introduction/getting-started.md#install-java)) |
| `marlin config [profile]` | Effective config with sources, and each `@Config` record's keys |
| `marlin config check [--profile p] [--strict] [--env-file f]` | Unknown keys and values that don't convert, for a profile; with `--strict`, also starts the app in check-only mode, reading secret stores, encrypted secrets and every `@Config` record, then exits before migrations and the port ([checking other profiles](../overview/configuration.md#checking-other-profiles)) |
| `marlin secrets init\|set\|list\|remove\|add-recipient --profile p` | Secrets kept in git, encrypted with age in `secrets-<profile>.yml` ([secrets](../overview/configuration.md#secrets)); `set <key> --generate` stores 32 random bytes in base64, such as a [column encryption key](../data/encrypted-columns.md) |
| `marlin ops profile [--url u] [--seconds 30] [--out f] [--profile p]` | Record a profile on a running app, download the `.jfr` and print the hottest methods ([profiles from the terminal](../techniques/ops.md#from-the-terminal)) |
| `marlin mcp` | MCP server over stdio for coding agents |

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

Running `marlin add` again is safe. Lines already in `build.gradle.kts`, tagged or written by hand,
are kept, and anything a newer CLI adds to the capability is filled in. After you upgrade the CLI,
rerun `marlin add <capability>` to pick up new pieces.

### Removing generated code

`marlin remove` with a [generator kind](#generate) and a name takes out what `marlin g` wrote:

```bash
marlin remove co OrdersController    # the controller, its test, and its entry in the module
marlin remove s OrdersService        # the service, its test, and its entries in providers and exports
marlin remove res customers          # the whole customers package, its tests, and AppModule's import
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
  `.env.example`. For `grpc`, it deletes the `.proto` file `marlin g grpc` wrote, unless other code
  uses its classes. A `grpc-client` keeps its `.proto`, since another service owns it;
- keeps migrations, including the one `marlin g res` wrote, and prints the command for a migration
  that drops the table. `marlin remove mig` is refused for the same reason;
- compiles the app afterwards and says whether it still compiles (`--no-check` skips that).

When code that stays still uses a class that would go, nothing is removed:

```
OrdersService is still used, so nothing was removed:
  src/main/java/com/example/shop/orders/controller/OrdersController.java:24  private final OrdersService service;
Change that code first, or pass --force to remove it anyway and fix these lines yourself.
```

`--force` removes it anyway and leaves those lines for you; code that stays is never edited.
Like `marlin g`, `marlin remove` needs a clean git tree, so `git restore .` undoes it, and
`--dry-run` shows everything first. `grpc` is both a kind and a capability: `marlin remove grpc`
removes the capability, and `marlin remove grpc Greeter` removes that service.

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
| entity, enum, dto, exception | `en`, `enum`, `dto`, `ex` | — |
| migration | `mig` | `src/main/resources/db/migration/V<n>__name.sql`, drafted from the `@Table` records when the project has `db/schema.json` (`--empty` to skip); `marlin g migration --list-undeclared` lists the indexes no `@Index` or `@Unique` declares, and writes nothing |
| mongo-migration | — | `src/main/java/<base-package>/migrations/V<n>Name.java`, a numbered `@Migration` class that runs before the app listens; automatically adds `marlin-mongo` if needed |
| resource | `res` | the whole CRUD feature, imported by the parent module |
| test | `test c`, `test s`, `test res` | tests for a class that exists; see [writing tests](#writing-tests) |
| builder, with | — | edits a record that exists: `@Builder` and its import, or `@With` with `implements <Record>With`; `marlin g builder Order --with` does both, and `marlin remove builder\|with Order` takes them away. See [builders and withers](../fundamentals/builders-and-withers.md) |
| app | — | in a workspace: a new app in `apps/<name>`; takes `--package`, `--arch`, `--server`, `--features` |
| library | `lib` | in a workspace: a new library in `libs/<name>`; `--into orders,billing` makes those apps use it (`--into all` for every app), `--publish` makes it publishable. See [workspaces](../fundamentals/workspaces.md) |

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
  status. The caller has the roles and permissions the route needs
  (`client.as(TestUser.of("test-user").roles("CLERK"))`).
- **Validation:** one test per constraint on the body, query and header parameters: the valid
  request with one field missing, empty, too long, not an email, or out of range, answered with
  400 and the field named in the problem.
- **Access:** 401 without credentials, and 403 for a signed-in caller without the roles or
  permissions.

A route like `GET /orders/{id}` needs an order that exists. When the controller has a `POST` on
`/orders` that returns a record with an `id`, the test creates one first and uses it. A service
method that takes an id does the same with the service's own `create...` method.

```java
@Test
void findOneAnswers200(TestClient client) {
    Order created = client.as(TestUser.of("test-user")).post("/orders", validCreateOrder()).json(Order.class);
    TestResponse response = client.as(TestUser.of("test-user")).get("/orders/" + created.id());
    assertEquals(200, response.status(), response.body());
    assertNotNull(response.json(Order.class));
}

@Test
void createRejectsAnInvalidCustomerEmail(TestClient client) {
    Map<String, Object> body = validCreateOrder();
    body.put("customerEmail", "not-an-email");
    TestResponse response = client.as(TestUser.of("test-user").roles("CLERK")).post("/orders", body);
    assertEquals(400, response.status(), response.body());
    assertTrue(response.body().contains("\"field\":\"customerEmail\""), response.body());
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
- `-p user`: the `user` folder nearest the base package. Several at the same depth is an error that
  lists them (a prompt in a terminal); none creates it.
- No `-p`: inside `src/main/java/...`, the current package; otherwise a folder named after the item
  (`marlin g s users` writes `users/service/UsersService.java` in the layer layout).
- The project's layout then adds its folder for the kind, unless the path already ends in it:
  `-p payments` and `-p payments.service` both write `payments/service/RefundsService.java`.
- `--flat` writes exactly where `-p` (or the current package) points, with no new folders.
- `--log` gives each class that does work (controller, service, repository, guard, interceptor,
  middleware, validator) an SLF4J logger, `log`. See [writing logs](../techniques/logging.md#writing-logs).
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

Here is `marlin g res payments` in each layout. The module stays at `payments/PaymentsModule.java`.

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
  PaymentsModule exports PaymentsRepository from its internal package. Move PaymentsRepository to
  the module's api package, or remove it from exports.
  ```

Projects created before `--arch` existed have no `architecture` key and keep the flat `feature`
layout. `marlin doctor` suggests adding the key.

`--dry-run` shows the plan. Generators never overwrite files, and refuse to run on a dirty git tree
unless you pass `--force`.
