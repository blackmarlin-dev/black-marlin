---
title: Workspaces and libraries
---

# Workspaces and libraries

A workspace is one repository and one Gradle build that holds several apps and the libraries they share. Each app is a normal Black Marlin app, and each library is a set of modules that apps import. It's the same idea as NestJS's monorepo mode, with a Gradle project per app and library instead of path aliases.

Use a workspace when you run several services that share code, such as sign-in, a domain model or a client for another system. For one app, `marlin new` without `--workspace` is simpler.

## Create a workspace

```bash
marlin new acme --workspace --package com.acme --apps orders,billing
cd acme
```

```text
acme/
├── marlin.yml                 # workspace: acme, base-package: com.acme
├── settings.gradle.kts        # includes every project in apps/ and libs/
├── gradle/libs.versions.toml  # the Black Marlin and JUnit versions, in one place
├── build-logic/               # marlin.app and marlin.library: Java 25, the processor, JUnit
├── gradlew
├── apps/
│   ├── orders/                # com.acme.orders, port 8080
│   └── billing/               # com.acme.billing, port 8081
└── libs/
```

Apps and libraries get their settings from `build-logic`, so their own `build.gradle.kts` lists only what they depend on. To change the Java version, the processor options or the Black Marlin version for every project, edit `build-logic` or `gradle/libs.versions.toml` once.

## Add apps

```bash
marlin g app payments                      # apps/payments, package com.acme.payments
marlin g app search --features postgres,security --arch hexagonal
```

`marlin g app` takes `--package`, `--arch`, `--server` and `--features`, as `marlin new` does. Each new app gets the next free port after the ones the other apps use, so they run side by side. A workspace app has no Gradle wrapper, settings or git repository of its own; it uses the workspace's.

## Add a library

```bash
marlin g library auth --into apps/orders
```

```text
libs/auth/
├── marlin.yml                                  # kind: library
├── build.gradle.kts                            # id("marlin.library")
└── src/
    ├── main/java/com/acme/auth/AuthModule.java     # exports AuthService
    ├── main/java/com/acme/auth/AuthService.java
    └── test/java/com/acme/auth/AuthServiceTest.java
```

`--into apps/orders` makes `orders` depend on the library and adds `AuthModule` to its `AppModule`'s imports:

```kotlin
// apps/orders/build.gradle.kts
implementation(project(":libs:auth")) // marlin:lib-auth
```

```java
@Module(imports = {HelloModule.class, AuthModule.class})
public final class AppModule {}
```

Any provider in `orders` can now inject `AuthService`. As with any module, only what `AuthModule` exports can be injected; see [modules from a library jar](./modules.md#modules-from-a-library-jar).

A library is a project like an app, so `marlin g` works inside it. Run `marlin g co tokens` in `libs/auth` and the controller goes into `AuthModule`, with a test that starts `AuthModule`. Every app that imports `AuthModule` then serves `/tokens`, and `marlin routes` in those apps lists it.

## Run commands

Inside an app's or library's folder, every command works as it does in a single app. From anywhere in the workspace, `--project` picks a project:

```bash
marlin routes --project apps/orders
marlin g res invoices --project apps/billing
```

At the workspace's root:

| Command | What it does |
| --- | --- |
| `marlin dev` | Runs every app, each on its own port, with one log stream; changing a library restarts the apps that use it |
| `marlin dev --project apps/orders,apps/billing` | Runs those apps |
| `marlin build` | Builds and tests every project, and installs each app in `apps/<name>/build/install` |
| `marlin test`, `marlin lint`, `marlin clean` | The same for the whole workspace |

Other commands need a project. Run at the root, they list the workspace's projects and say how to pick one.

When `marlin dev` runs several apps, each app learns the others' addresses as `marlin.discovery.services.<name>`, so a client with `service: billing` reaches the `billing` app. See [service discovery](./service-discovery.md).

## What comes next

Not available yet (ADR 0056, phase 3):

- publishing a library to a Maven repository, for use outside the workspace;
- a Docker image per app.

Until then, `marlin add docker` and the CI targets are refused in workspace apps. Build with `marlin build` and package `apps/<name>/build/install/<name>` yourself.

## Related pages

- [Modules](./modules.md): imports, exports and modules from a library jar
- [Service discovery](./service-discovery.md): how apps find each other by name
- [CLI](./cli.md): every command and generator
