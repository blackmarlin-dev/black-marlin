---
title: FAQ
---

# Frequently asked questions

Short answers, each with a link to the page that says more.

## Getting started

### Which Java version does Marlin need?

Java 25. Marlin uses only final language features, never `--enable-preview`, so an app builds on
any Java 25 JDK. Without one, `marlin java install` installs Temurin 25 through SDKMAN, mise,
Homebrew or winget, and shows each command before it runs it. See
[Installation](../introduction/getting-started.md).

### Do I have to use the `marlin` CLI?

No. A Marlin app is a plain Gradle project: `./gradlew build`, `./gradlew test` and
`./gradlew run` work without the CLI. The CLI writes code you would otherwise write by hand
(`marlin g res`, `marlin add postgres`), runs the app with restarts (`marlin dev`) and reads the
app's metadata (`marlin routes`, `marlin explain`). What it writes is ordinary source you own.
See the [CLI overview](../cli/overview.md).

### Gradle or Maven?

`marlin new` writes a Gradle build, and the CLI's commands run Gradle. The framework itself is
published to Maven Central, so a Maven build can use it with `marlin-processor` as an annotation
processor, but the CLI doesn't support Maven projects yet.

### Can I write Marlin apps in Kotlin?

Not today. The annotation processor reads Java sources, and the generated wiring is Java. Kotlin
through kapt or KSP isn't supported or tested.

### Is there an Express-style API, with routes in one file?

It's planned. Both styles will compile to the same routes and pipeline, so an app can start with
`app.get(...)` routes and move to modules later. Today, apps use modules, controllers and
providers. See [Styles](../fundamentals/styles.md).

## How Marlin works

### Does Marlin use reflection?

Not in its wiring. The annotation processor writes each module's wiring, repositories and
validators as Java source under `build/generated`, and the app runs that code. There's no
classpath scanning and there are no runtime proxies: `@Transactional` and `@Cached` work through
generated subclasses. Open the generated files to see exactly what runs, and set breakpoints in
them. See [Compile-time wiring](../fundamentals/compile-time-wiring.md).

### What does "fail the build" mean in practice?

Mistakes that other frameworks find at startup or in production stop `./gradlew build`, with the
file, the line and the fix: a provider nobody provides, a dependency cycle, a route without an
access rule, a `@Param` the path doesn't have, a query on a column the table doesn't have.
Configuration is checked as the app starts, all at once. Each message names what to change.

### Is it reactive?

No. Each request runs on its own virtual thread, so blocking JDBC and HTTP calls are cheap, and
code reads top to bottom. For several calls at once, `async` and `await` run them in parallel.
A reactive API in the core isn't planned. See
[Async and parallel work](../overview/controllers.md#async-and-parallel-work).

### Which HTTP server does it run on?

Helidon WebServer by default, or the JDK's built-in server (`--server jdk`) for small services
and tools. Routes, middleware and tests are the same on both. See
[Servers and engines](../fundamentals/servers.md).

### Can I see why a route answers the way it does?

`marlin routes` lists every route with who may call it, its guards, interceptors, body and
errors. `marlin explain <Module>` shows what a module provides and serves. In dev, the Dev UI at
`/_marlin` shows requests, their SQL and the logs. See [Dev mode](../fundamentals/dev-mode.md).

## Coming from other frameworks

### How is Marlin different from Spring Boot?

Spring Boot wires the app at startup, by scanning the classpath and building proxies. Marlin
wires it at compile time, as source code you can read, and checks it while it compiles. Modules
list what they provide and export, as in NestJS, so a service can't reach into another module's
internals. Routes are denied unless they say who may call them. See
[Coming from Spring Boot](../introduction/coming-from-spring-boot.md).

### How is it different from NestJS?

The structure is the same: modules, controllers, providers, guards, interceptors and pipes as
typed parameters. The differences are Java, the build checks that TypeScript decorators can't
make, and batteries such as the data layer, queues and accounts in the framework. See
[Coming from NestJS](../introduction/coming-from-nestjs.md).

### And Quarkus or Micronaut?

They also do much of their work at build time. Marlin's generated wiring is meant to be read: one
plain Java file per module, without bytecode generation, and every error names its fix. Its
structure is NestJS's, and its CLI reads the app's metadata to generate code into the right
place and inspect what the app does.

### Can I use JPA or Hibernate?

Marlin's data layer is its own: records as entities, repositories generated at compile time and
checked against the schema, and SQL you can see. A runtime ORM with sessions, proxies and lazy
loading isn't planned. Any JDBC library can still be provided as a provider, and `Db` runs your
own SQL. See [Repositories](../data/repositories.md) and [SQL with `Db`](../data/sql.md).

### Can I use other Java libraries?

Yes. Provide an object from a `@Provides` method in a module and inject it like any provider.
Libraries that need classpath scanning or runtime proxies to work will still do that themselves.

## Features

### Which databases are supported?

Postgres for relational data, MongoDB, and Redis. MySQL and Oracle are proposed (ADR 0048): an
app will have one relational database, of the kind it chooses. See [Entities](../data/entities.md),
[MongoDB](../data/mongodb.md) and [Redis](../data/redis.md).

### Does it support multi-tenancy?

Yes, by a tenant column: `@TenantId` on the entity, and `Tenants` saying where the tenant comes
from, such as a token claim. Every generated query then filters by it. See
[Multi-tenancy](../data/entities.md#multi-tenancy).

### GraphQL, WebSockets?

[Server-sent events](../techniques/server-sent-events.md) are built, on both engines, and
[WebSockets](../techniques/websockets.md) on the Helidon engine.
GraphQL isn't on the roadmap yet. See the [roadmap](roadmap.md).

### Does it build native images?

Yes: `marlin add native` builds the app into one executable with GraalVM. Apps that stay on the
JVM start faster with the AOT cache the Dockerfile makes. See
[Native images and the AOT cache](../deployment/native-and-aot.md).

### Is Marlin faster than Spring Boot?

There are no published numbers yet. The repository has benchmarks (`benchmarks/`), but they run
on a laptop, and claims wait until they run on dedicated hardware with the method published.

## The project

### Is it ready for production?

Version 0.1 is the first release. Before 1.0, a minor version may change APIs; each change that
needs work on your side is marked **Breaking** in the changelog, with what to change. See
[For companies](companies.md).

### What's the license?

Apache License 2.0, for the framework, the CLI and the code they generate in your project.

### How do I report a bug or a vulnerability?

Bugs and questions go to
[GitHub issues](https://github.com/blackmarlin-dev/black-marlin/issues). Report vulnerabilities
privately, as the
[security policy](https://github.com/blackmarlin-dev/black-marlin/blob/main/SECURITY.md) says.

### How can I contribute?

Read
[`CONTRIBUTING.md`](https://github.com/blackmarlin-dev/black-marlin/blob/main/CONTRIBUTING.md).
Check in first, even for a small fix: comment on an issue, or open one, and wait for a
maintainer to assign it to you. Then open a pull request that says `Closes #<issue>`. Pull
requests without an assigned issue are closed with a note saying how to start.
