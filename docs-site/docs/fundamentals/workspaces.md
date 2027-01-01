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
├── build-logic/               # marlin.app and marlin.library: Java 25, processor, JUnit
├── gradlew
├── apps/
│   ├── orders/                # com.acme.orders, port 6275
│   └── billing/               # com.acme.billing, port 6276
└── libs/
```

Apps and libraries get their settings from `build-logic`, so their own `build.gradle.kts` lists only what they depend on. To change the Java version, the processor options or the Black Marlin version for every project, edit `build-logic` or `gradle/libs.versions.toml` once.

## Add apps

```bash
marlin g app payments                      # apps/payments, package com.acme.payments
marlin g app search --features postgres,security --arch hexagonal
```

`marlin g app` takes `--package`, `--arch`, `--server` and `--features`, as `marlin new` does. For a gateway, `--routes-to all` (or `--routes-to orders,billing`) also writes its routes from the other apps' controllers; see [routes from your apps](../microservices/gateway.md#routes-from-your-apps). Each new app gets the next free port after the ones the other apps use, so they run side by side. A workspace app has no Gradle wrapper, settings or git repository of its own; it uses the workspace's. Like an app from `marlin new`, it starts with a Dockerfile; see [Docker images](#docker-images-and-kubernetes).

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

Several apps can use one library: `--into orders,billing`, or `--into all` for every app in the workspace. (`all` can't be an app's name.)

Any provider in `orders` can now inject `AuthService`. As with any module, only what `AuthModule` exports can be injected; see [modules from a library jar](../overview/modules.md#modules-from-a-library-jar).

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
| `marlin add postgres redis --project all` | Adds the capabilities to every app; `--project orders,billing` adds them to some. `marlin remove` takes the same |
| `marlin add docker` | A Dockerfile for every app and [one `compose.yaml`](#docker-images-and-kubernetes) for the workspace |
| `marlin build` | Builds and tests every project, and installs each app in `apps/<name>/build/install` |
| `marlin build --project orders` | Builds and tests `orders` and the libraries it uses, nothing else; `--project orders,billing` for several. `test`, `lint` and `clean` take the same |
| `marlin test`, `marlin lint`, `marlin clean` | The same for the whole workspace |

Other commands need a project. Run at the root, they list the workspace's projects and say how to pick one.

### Postgres, Redis and Kafka in every app

Give each app its own connections with `marlin add ... --project all`, rather than putting them in a shared library (`marlin add postgres` in a library says so). Each service then has its own database, migrations, Kafka consumer group, health checks and secrets, configured in its own `application.yml`. One service can then change its schema, or move to another database, without touching the others. What `marlin add` writes is generated, so having it in every app costs nothing to keep up.

Use libraries for code the apps share: event and request records, gRPC contracts, clients of another service, and services such as `AuthService`.

When `marlin dev` runs several apps, each app learns the others' addresses as `marlin.discovery.services.<name>`, so a client with `service: billing` reaches the `billing` app. `marlin g client billing` in another app of the workspace writes `service: billing` for you, with an address in `application-test.yml` that a test which calls billing points at a `StubServer`. See [service discovery](../microservices/service-discovery.md).

Event records the apps share go in a library too: `marlin g event order-placed` in `libs/events` compiles it against marlin-kafka without a broker of its own, and `marlin g consumer invoicing --event OrderPlaced` in an app that uses the library finds the record there.

## Docker images and Kubernetes

Each app ships as its own image, but the workspace runs on your machine from one `compose.yaml` at its root. Run `marlin add docker` at the root:

```text
acme/
├── compose.yaml          # every app, and one container per service they use
└── apps/
    ├── orders/
    │   ├── Dockerfile    # packages apps/orders/build/install/orders
    │   ├── .dockerignore
    │   └── k8s/          # after marlin add kubernetes
    └── billing/
        ├── Dockerfile
        └── .dockerignore
```

The workspace's `compose.yaml` runs:

- **one Postgres**, with a database for each app that uses it. A short `databases` job makes any that are missing each time it starts, so an app added later gets its database too;
- **one Redis, one Kafka** (and MongoDB or Consul when an app uses them), shared by the apps;
- **each app with a Dockerfile**, on its own port on your machine (6275, 6276 and so on, as in `marlin dev`). Each app finds the others by name (`http://billing:6275`), as `marlin dev` tells it.

```bash
docker compose up -d                                      # the services, for marlin dev
marlin build && docker compose --profile apps up --build  # the apps too, as in production
```

The apps are in the `apps` profile, so `docker compose up -d` starts only the services. After `marlin add` or `marlin remove` in an app, run `marlin add docker` again to rewrite the file; a `compose.yaml` you've edited is kept. Apps don't get a `compose.yaml` of their own. One that marlin wrote before is deleted while you haven't edited it.

To build one app's image:

```bash
cd apps/orders
marlin build && docker build -t orders .
```

`marlin build` in an app's folder builds the libraries it uses too, and puts their jars in `build/install/orders/lib`, so the image needs nothing from the rest of the workspace.

Kubernetes files stay per app, since each app is deployed on its own: `k8s/base`, and overlays for staging and prod. `marlin add kubernetes` at the root writes them for every app. A development cluster works like `compose.yaml`: the apps' dev overlays hold only the apps, and `k8s/dev` at the root includes them and runs each service once, with a Postgres database per app (a short Job makes any that are missing):

```bash
marlin build && docker compose --profile apps build && kubectl apply -k k8s/dev
```

To deploy the apps to dev, staging and prod from the workspace's pipeline, run `marlin add deployment` at the root; see [deployments](../deployment/pipelines.md#deployments).

`marlin remove docker` (or `kubernetes`) takes the files out again, at the root for every app or with `--project` for some. Files you've edited are kept, and so is Kubernetes' `secrets.env`.

Libraries aren't deployed, so these commands refuse to run in a library's folder.

## One pipeline for the workspace

Apps in a workspace share libraries and the build, so the workspace has one pipeline. Run this at the root:

```bash
marlin add github-actions    # or gitlab-ci
```

The pipeline builds and tests every project on each push and pull request. On `main`, it also builds and pushes an image for each app with a Dockerfile, one job per app:

| CI | Image for `apps/orders` |
| --- | --- |
| GitHub Actions | `ghcr.io/<owner>/<repository>/orders`, tagged with the commit and `latest` |
| GitLab CI | `$CI_REGISTRY_IMAGE/orders`, tagged the same way |

The list of apps is written into the file. `marlin g app` and `marlin add docker` add the new app to it, unless you've edited the file. In that case, add the app to the list yourself. Run in an app's folder, `marlin add github-actions` refuses and points to the root.

## Publish a library

Apps in the workspace use a library straight from `libs/`. To use it from another repository, publish it to a Maven repository:

```bash
marlin g library auth --publish       # a new library, ready to publish
marlin add publish                    # in libs/auth, for a library you already have
```

This adds Gradle's `maven-publish` plugin to the library's `build.gradle.kts`, with a block between `// marlin:publish` markers. `marlin remove publish` takes it out again. To publish, run this at the workspace's root:

```bash
./gradlew :libs:auth:publish
```

| Setting | What it does |
| --- | --- |
| no settings | Publishes to `libs/auth/build/repo`, to check the result |
| `MARLIN_REPO_URL`, or `-PmarlinRepoUrl=...` | Publishes to that repository, such as Nexus, Artifactory or GitHub Packages |
| `MARLIN_REPO_USER`, `MARLIN_REPO_PASSWORD` | The login for a repository that needs one |

The library is published as `<group>:auth:<version>`, with the `group` and `version` in its `build.gradle.kts`; change them there. The jar carries the library's wiring and its sources jar comes with it. The POM lists the exact Black Marlin versions the library was built with, so users don't need the Black Marlin BOM. Run at the workspace's root, `marlin add publish` makes every library publishable.

## Use a library from another repository

In the other app's `build.gradle.kts`, add the repository and the dependency:

```kotlin
repositories {
    mavenCentral()
    maven { url = uri("https://maven.acme.internal/releases") }
}

dependencies {
    implementation("com.acme.auth:auth:0.1.0")
}
```

Then import the library's module, as in the workspace:

```java
@Module(imports = {HelloModule.class, AuthModule.class})
public final class AppModule {}
```

The processor finds the library's routes, config and modules in its jar, so `marlin routes`, the OpenAPI document and the TypeScript client include them. The library must be built with the same Black Marlin version as the app. If it isn't, the build warns that the CLI can't list the library's routes; the routes still work.

To work on a library and an app from different repositories at the same time without publishing, use a Gradle composite build. In the app's `settings.gradle.kts`, add `includeBuild("../acme")`, and Gradle builds the library from source in place of the published jar.

## Testing

Each project has its own tests, and `marlin test` at the root runs them all. A library's tests
start its module on its own, as an app that imports it would wire it. `marlin g lib` writes one:

```java
package com.acme.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

/** Starts AuthModule on its own, as an app that imports it would wire it. */
@MarlinTest(AuthModule.class)
class AuthServiceTest {

    @Test
    void isExported(AuthService service) {
        assertEquals("auth", service.describe());
    }
}
```

The library's `src/test/resources/application-test.yml` holds settings for these tests only;
apps that import the library use their own. `marlin test --project orders` runs the tests of
`orders` and of the libraries it uses.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| A multi-module Maven or Gradle build | Monorepo mode (`nest g app`), or Nx | `marlin new acme --workspace` |
| A shared module with `@Configuration` | A library in `libs/`, `nest g library` | A library in `libs/`, `marlin g lib` |
| Import the module's configuration | Path aliases such as `@app/auth` | `implementation(project(":libs:auth"))` and the module in `imports` |
| A `docker-compose.yml` you write | — | `marlin add docker` writes one for every app |

## When it fails

| Problem | Error |
| --- | --- |
| A command that needs one project, run at the root | `error: /path/to/acme is the acme workspace, not an app. Run this in one of its projects, or here with --project: apps/billing, apps/orders, libs/auth.` |
| A connection added to a library | ``error: postgres is a connection each app keeps for itself (its own database or broker settings, health checks and secrets), so a library can't hold it. Add it to the apps instead: `marlin add postgres --project all` at the workspace's root, or `--project orders,payment` for some. Keep shared code here: records, clients and services.`` |
| A Black Marlin version or module that isn't on Maven Central, such as one built from main | `marlin build` says so, and to add `mavenLocal()` to the workspace's `settings.gradle.kts` |

## Related pages

- [Modules](../overview/modules.md): imports, exports and modules from a library jar
- [Service discovery](../microservices/service-discovery.md): how apps find each other by name
- [CLI](../cli/overview.md): every command and generator
