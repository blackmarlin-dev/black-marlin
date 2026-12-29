# 0093. Maven builds beside Gradle

**Status:** Proposed, after launch · **Date:** 2026-12-29 · **Builds on:** [0017](0017-deployment-files-from-capabilities.md), [0046](0046-performance-programme.md), [0056](0056-workspaces-and-libraries.md), [0071](0071-the-docs-site.md), [0073](0073-installing-java.md)

## Context
Every app `marlin new` creates builds with Gradle: `build.gradle.kts`, the wrapper, and
`marlin add` and `marlin remove` editing the dependencies between markers. Nearly every CLI
command that builds or runs an app calls Gradle tasks, including `run`, `test`, `build`, `db
sync`, `seed`, `deploy`, the native and AOT builds and workspaces.

Many Spring Boot teams build with Maven. Their CI, their internal repositories and their habits
are Maven's, and "we'd have to move to Gradle" is a reason not to try a framework. Marlin has
nothing that needs Gradle: the processor is a standard annotation processor and a javac plugin,
and the framework is ordinary jars with a BOM.

## Decision

### MV1. `marlin new --build maven`
- Gradle stays the default. `--build maven` writes a `pom.xml` and the Maven wrapper (`mvnw`),
  so nobody installs Maven, as nobody installs Gradle (ADR 0073). `marlin.yml` records
  `build: maven`.
- The `pom.xml` does what `build.gradle.kts` does:
  - imports `marlin-bom` in `dependencyManagement`;
  - sets `maven.compiler.release` to 25 with `-parameters` and `-Xplugin:Marlin`;
  - lists `marlin-processor` in the compiler plugin's `annotationProcessorPaths`;
  - runs JUnit through Surefire, with the JaCoCo plugin;
  - has `exec:java` for `marlin dev`, with `-XX:+UseCompactObjectHeaders`.
- The edited parts sit between the same `marlin:` markers, as XML comments. Everything else
  is the developer's.

### MV2. One build interface in the CLI
- Commands ask for what they need: run, test, build, package, install locally, native image or
  AOT cache. The interface turns each into Gradle tasks or Maven goals. No command names a
  Gradle task directly any more.
- `marlin add` and `marlin remove` edit `pom.xml` dependencies and plugins between the markers,
  and keep the file's own layout.
- `marlin doctor` names the build it found, and says when `marlin.yml` and the files disagree.

### MV3. Deployment files for both
The Dockerfile, the GitHub Actions workflow and the native and AOT steps (ADR 0017, ADR 0046)
each get a Maven version, chosen from `marlin.yml`. The images are the same; only the build
stage differs.

### MV4. Docs with both
Pages that show a build file or a build command get Gradle and Maven tabs, as ADR 0071
planned. The reader's choice is remembered across pages.

### MV5. Checked like Gradle
The e2e creates a Maven app beside the Gradle ones and takes it through `add`, `g res`, `test`,
`build`, `db sync` and the Docker build. CI runs it.

## Phases
1. Single apps: `marlin new --build maven`, the build interface, `run`, `dev`, `test`, `build`,
   `add` and `remove`, the Dockerfile and CI workflow, the docs tabs, and the e2e.
2. Native images and the AOT cache through Maven plugins, and `marlin deploy`.
3. Workspaces as Maven multi-module builds: an aggregator `pom.xml` with the apps and libraries
   as modules. This changes ADR 0056's "Gradle is Marlin's build". Until then,
   `marlin new --workspace --build maven` stops and says why.

## Not doing
- Converting an existing app from one build to the other. Create a new app and move the code,
  or edit the build by hand.
- Other build tools, such as Bazel, sbt or Ant.
- Building the framework itself with Maven. Its repository stays on Gradle.

## Consequences
- Every CLI change that builds, runs or adds a dependency must work for both builds. The build
  interface is where that's done.
- The e2e takes longer by one app.
- Maven users read `pom.xml` and run `./mvnw`, with nothing of Gradle's to learn.
