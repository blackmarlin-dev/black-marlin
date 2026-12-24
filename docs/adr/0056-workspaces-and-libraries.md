# 0056. Workspaces and libraries

**Status:** accepted; built · **Date:** 2026-12-22 · **Builds on:** [0010](0010-project-layouts-chosen-at-creation.md), [0032](0032-service-names-and-contracts.md), [0039](0039-config-scoped-to-modules-and-chosen-sources.md)

## Context
Spring Boot teams split a codebase into Maven or Gradle subprojects to enforce boundaries, share
code between apps and build faster. NestJS has a "monorepo mode": one repository with `apps/`
and `libs/`, `nest g library auth`, and imports through a path alias.

In Marlin, one project already enforces boundaries: `@Module` imports and exports are checked at
build time, and `--arch modular` refuses another module's `internal` classes. What's missing is
the other half:
- **The CLI sees one project.** `marlin.yml`, `marlin g`, `add`, `dev`, `routes` and the contract
  tools assume a single Gradle project.
- **Libraries have no tooling.** A library would be a jar of `@Module` classes compiled with the
  processor. Because `imports` are class references and each jar gets its own generated wiring,
  a module from a jar should wire exactly like a local one, without scanning. But nothing
  generates a library, no test proves a separately compiled module works, and the CLI's route
  tools read only the app's own `marlin-metadata.json`, so a library's controllers serve requests
  but `marlin routes`, `contract check` and the offline TypeScript client miss them.
- A monorepo (a repository decision) isn't the same as a multi-project build (a build decision).
  A workspace is both: one repository, one Gradle build, several apps and libraries.

## Decision

### Libraries are jars with modules
- A processor test compiles a library first and an app against it: module wiring, config
  records, routes, access rules and generated repositories across the jar boundary. This comes
  first; whatever it finds is fixed before the rest.
- The processor writes each jar's `marlin-metadata.json` under a name that includes the library,
  and the CLI merges the metadata of every library on the app's classpath, so routes, contract
  checks, OpenAPI and the TypeScript client see library routes.

### Workspaces
- `marlin new acme --workspace` writes a Gradle multi-project: `apps/`, `libs/`, one version
  catalog, shared build logic that applies the processor and Java settings everywhere, and a
  `marlin.yml` at the root that lists the projects.
- `marlin g app orders` and `marlin g library auth` add projects. A library has a `@Module`, the
  `java-library` plugin and no `Main`; apps depend on it with `project(":libs:auth")`, and
  `marlin g library` registers it in the app's `AppModule` when asked (`--into apps/orders`).
- Every command runs from a project folder as today, or from the root with
  `--project apps/orders`. `marlin dev` from the root runs one app, or several with
  `--project apps/orders,apps/billing`. The roadmap's system of services from one command
  (`marlin new fintech-backend --services user-service,payment-service`) becomes a workspace
  with one app per service, each named as ADR 0032 names services.
- `marlin build` builds what changed; `marlin add docker` writes one image per app.

### Libraries outside the workspace
- `marlin g library --publish` adds Maven publishing to an internal repository, and the guide
  shows using a library from another repository through Maven or a Gradle composite build.

## Phases
1. The cross-jar processor test and what it finds; merged metadata in the CLI.
2. `--workspace`, `marlin g app`, `marlin g library`, `--project` across commands.
3. Publishing libraries, the guide, Docker images per app.

### Phase 1 as built (2026-12-23)
- `LibrariesTest` compiles a library, then an app against its classes without its sources. The
  app wires the library's module and serves its routes. It injects the exported provider, and the
  library's `@Config` record reads the app's config. The library's `@Authenticated` route answers
  401 until the app's own `Authenticator` signs the caller in. Injecting a provider the library
  doesn't export fails the build with the usual message. All of this worked without changing the
  processor: annotations are kept in class files and each jar carries its own `_Wiring` classes.
  The test compiler gained `Compilation.compileAgainst(library, sources)`.
- Runtime readers (OpenAPI, AsyncAPI, the Dev UI, access names, `/_marlin/client.json`) already
  read every `META-INF/marlin/marlin-metadata.json` on the classpath, so the library's jar keeps
  that name. Only the CLI, which reads the app's build output, missed library routes.
- Merging changed from the plan. The CLI doesn't know the app's classpath without running Gradle,
  but the processor does, and it knows exactly which library modules the app imports. So:
  - each compilation also writes a copy of its metadata without libraries, and one pointer file
    per module naming that copy (where these live changed in phase 3, below);
  - compiling the app, the processor follows imports into modules it isn't compiling, transitively,
    reads each one's pointer and copy from the compile classpath, and embeds each library once
    under `libraries` in the app's metadata;
  - the CLI's `metadata::with_libraries` merges `libraries` into the top-level lists and maps
    (modules, routes, groups, config, clients, events, gRPC, schemas, enums, unions, services,
    catalog). The app's own entries win on a clash. Runtime readers ignore the key, so nothing is
    counted twice.
- A module from a jar without a pointer, such as one built with an older processor, gives a build
  warning saying to rebuild the library. Its routes still serve, but the CLI can't list them.
- Reading from the compile classpath is new for the processor, which tells Gradle it's
  `aggregating`. Apps without libraries never read anything, so they're unaffected. Phase 2's
  workspace e2e checks a real Gradle build with libraries.

### Phase 2 as built (2026-12-23)
- `marlin new acme --workspace [--apps orders,billing]` writes:
  - `settings.gradle.kts`, which includes every folder in `apps/` and `libs/` that has a
    `build.gradle.kts`;
  - `gradle/libs.versions.toml` with the Marlin and JUnit versions;
  - `build-logic/`, an included build with three precompiled plugins: `marlin.java` (Java 25,
    the BOM, the processor, JUnit, `-parameters`), `marlin.app` (plus `application`) and
    `marlin.library` (plus `java-library`);
  - the Gradle wrapper, and a root `marlin.yml` with `workspace:` and `base-package:`.

  The root `marlin.yml` doesn't list the projects, as planned; the folders are the list, for
  Gradle and the CLI alike. `--features`, `--db` and `--auth-default` are refused there, since
  they belong to apps.
- `marlin g app orders` runs `marlin new` into `apps/orders`:
  - its package is the workspace's base package plus the name;
  - its build file applies `marlin.app` and has no settings, wrapper, git, Dockerfile or CI of
    its own;
  - it takes `--package`, `--arch`, `--server` and `--features`;
  - each new app gets the next port after the ones existing apps use, so `marlin dev` runs them
    side by side as configured.
- `marlin g library auth [--into apps/orders]` writes `libs/auth`: `kind: library` in its
  `marlin.yml`, `AuthModule` exporting `AuthService`, and a test that starts the module.
  `--into` adds `implementation(project(":libs:auth"))` to the app's dependencies and imports
  `AuthModule` in its `AppModule`. An app and a library can't share a name, because Gradle
  project names would clash.
- Each app and library is an ordinary project to the CLI, so every command works in its folder,
  or from anywhere with `--project apps/orders`. Gradle runs through the workspace's wrapper from
  the project's folder, so it runs that project's tasks.
- From the workspace root:
  - `marlin dev` runs every app, not one as planned, the way it already ran a folder of services;
    `--project apps/orders,apps/billing` runs a subset;
  - `marlin build`, `test`, `lint` and `clean` run for the whole workspace, and Gradle skips
    what's up to date;
  - other commands say which projects there are and how to pick one with `--project`.
- In a library, `marlin g` and `marlin add` register code in the library's module instead of
  `AppModule`, and generated tests start that module.
- `marlin new` inside a workspace is refused and points to `marlin g app`. `marlin add docker`,
  `kubernetes` and the CI targets were refused in workspace apps until phase 3.
- The e2e creates a workspace with two apps and a library one of them uses. The library gets a
  controller, and `marlin build` builds all three with their tests. `marlin routes` for that app
  lists the library's route, and the other app's routes don't. This confirms phase 1's
  compile-classpath read in a real Gradle build: the processor finds the library's pointer and
  metadata copy in the library project's classes folder.
- Found and fixed along the way:
  - `marlin g` registered classes at the first `@Module` text in the file, even inside a Javadoc
    `{@code @Module(...)}`. It now skips comments and strings.
  - `marlin dev` didn't restart an app when a library it uses changed. It now watches the
    libraries named in the app's build file.
  - The build-logic plugins target Java 17 for both Java and Kotlin, which avoids Gradle's
    mismatched-target warning.
- The roadmap's `marlin new <name> --services a,b` is now `marlin new <name> --workspace --apps a,b`.

### Phase 3 as built (2026-12-24)
- **Publishing.** `marlin g library auth --publish`, or `marlin add publish` in a library, adds
  `maven-publish` to its build file with a block between `// marlin:publish` markers:
  - a `library` publication from the Java component, with a sources jar;
  - `versionMapping { fromResolutionResult() }`, so the POM pins the Black Marlin versions the
    library resolved and users need no BOM;
  - one repository: `MARLIN_REPO_URL` or `-PmarlinRepoUrl`, defaulting to `build/repo`, with a
    login from `MARLIN_REPO_USER` and `MARLIN_REPO_PASSWORD` when set.

  `marlin remove publish` takes the block out and leaves the file as generated. At the workspace
  root, `marlin add publish` covers every library. The coordinates are the library's `group` and
  `version` and its folder name.
- **Found by publishing: library metadata was invisible in jars.** javac's `Filer.getResource`
  finds a jar's resources only under folders that are valid package names, so `META-INF/...`
  inside a jar is out of its reach. Phase 1's pointer and copy worked from a classes folder, which
  is how workspace libraries reach an app, but not from a published jar. Both now sit next to the
  module's class: `lib/auth/AuthModule.marlin` points at `lib/auth/AuthModule.marlin.json`.
  `LibrariesTest` now compiles the app against jars of the libraries, which fails with the old
  layout. A trial confirmed it in Gradle: a separate app depending on the published jar
  embeds the library's metadata with no warning. `META-INF/marlin/marlin-metadata.json` stays
  where it is, since runtime readers load it through the class loader, which reads jars fully.
- **Docker and Kubernetes per app.** The refusal is gone. In an app's folder the files are the
  single-app ones: `marlin build` there builds the libraries the app uses and puts their jars in
  `build/install/<app>/lib`, so the image needs nothing else from the workspace. Images are named
  after the app's folder, which is its Gradle project name. `marlin g app` now writes a Dockerfile,
  as `marlin new` does. In a library the commands refuse, since libraries aren't deployed. At the
  root, `marlin add docker` and `marlin add kubernetes` run for every app.
- **One compose.yaml per workspace (2026-12-24).** Per-app compose files each started their own
  Postgres, Redis and Kafka on the same ports, so two of them couldn't run together. Dockerfiles
  and Kubernetes files stay per app, since each app is deployed on its own, but compose is for one
  machine. So the workspace gets one root `compose.yaml`, written by `marlin add docker` (at the
  root or in an app) and rewritten after `marlin remove`:
  - one container per service any app uses. Postgres has a database per app, made by a
    `databases` job that runs with every `up`, because Postgres' init scripts run only on an
    empty volume and would miss an app added later;
  - each app with a Dockerfile, in the `apps` profile, so `docker compose up -d` starts only the
    services for `marlin dev`. The app listens on its prod port inside its container and gets its
    own port on the host. It finds the others through `marlin.discovery.services.<name>`, passed
    as arguments, as `marlin dev` does.
  Apps' own compose files that marlin wrote are deleted while unedited.
- **Removing deployment files (2026-12-24).** `marlin remove docker | kubernetes |
  github-actions | gitlab-ci` deletes the stamped files that are unedited, and keeps edited ones
  and `secrets.env`. At the root it covers every app (and the root `compose.yaml` or pipeline);
  `--project a,b` and `--project all` work for `marlin remove` as for `marlin add`.
- **Connections stay in apps (2026-12-24).** `marlin add postgres | mongo | redis | kafka |
  consul` refuses in a library and points to `--project all`. In a library they'd write an
  `application.yml` that every app's classpath would also carry, and their modules wouldn't reach
  the apps. gRPC stays allowed, for libraries of shared contracts.
- **One pipeline per workspace.** `marlin add github-actions` or `gitlab-ci` at the root writes a
  pipeline that builds and tests everything (`./gradlew build installDist`), then builds and
  pushes an image per app with a Dockerfile, as a matrix: `ghcr.io/<repository>/<app>` or
  `$CI_REGISTRY_IMAGE/<app>`. The GitHub artifact also holds `settings.gradle.kts`, so its paths
  start at the workspace's root whatever the number of apps. The apps are listed in the file;
  `marlin g app` and `marlin add docker` rewrite an unedited pipeline to add the new app. In an
  app's folder, the CI targets refuse and point to the root. Single-app pipelines are unchanged.
- **Guide.** The workspaces guide covers Docker and Kubernetes per app, the pipeline, publishing,
  and using a library from another repository through a Maven repository or a Gradle composite
  build (`includeBuild`). A trial confirmed the composite build: with nothing published, the
  other app built the library from source and its test passed.

## Not doing
- Path aliases or source sharing without a jar: a library is a Gradle project.
- Other build tools (Maven workspaces, Bazel). Gradle is Marlin's build.

## Consequences
- "A library is just a jar with modules" becomes a tested statement.
- The CLI's project model grows from one project to a list, which most commands must respect.
- Single-project apps don't change.
