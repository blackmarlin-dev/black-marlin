# 0056. Workspaces and libraries

**Status:** accepted; phase 1 built · **Date:** 2026-12-22 · **Builds on:** [0010](0010-project-layouts-chosen-at-creation.md), [0032](0032-service-names-and-contracts.md), [0039](0039-config-scoped-to-modules-and-chosen-sources.md)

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
  - each compilation also writes `META-INF/marlin/libraries/<first module>.json`, its metadata
    without libraries, and one `META-INF/marlin/modules/<module>` file per module pointing at it;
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

## Not doing
- Path aliases or source sharing without a jar: a library is a Gradle project.
- Other build tools (Maven workspaces, Bazel). Gradle is Marlin's build.

## Consequences
- "A library is just a jar with modules" becomes a tested statement.
- The CLI's project model grows from one project to a list, which most commands must respect.
- Single-project apps don't change.
