---
sidebar_position: 2
title: Getting started
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Getting started

In this guide, you will install the `marlin` CLI, scaffold a new Black Marlin application, explore its structure, and generate your first CRUD resource.

## Prerequisites

- **Java 25** (a JDK). [Install Java](#install-java) shows how, or `marlin java install` does it
  for you.
- **Docker** (optional, for Postgres/Redis in `marlin dev` and Testcontainers tests)

## Install the CLI

```bash
# macOS and Linux (Homebrew)
brew install blackmarlin-dev/tap/marlin

# Or without Homebrew (downloads release binary and verifies checksum)
curl -fsSL https://blackmarlin.dev/install.sh | sh

# Or with Rust / Cargo
cargo install marlin-cli
```

On Windows, download `marlin-x86_64-pc-windows-msvc.zip` from [GitHub Releases](https://github.com/blackmarlin-dev/black-marlin/releases) and add `marlin.exe` to your `PATH`. Verify the installation:

```bash
marlin --version
```

## Install Java

Black Marlin apps run on Java 25, the current long-term support release. You install Java once.
Gradle, the build tool, comes with each project through its wrapper (`./gradlew`), so you don't
install Gradle or Maven.

<Tabs groupId="java-installer">
<TabItem value="marlin" label="marlin" default>

`marlin java install` uses the installer you already have: SDKMAN, Homebrew on macOS or winget on
Windows. With none, it offers to install SDKMAN. It shows each command and asks before running it.

```bash
marlin java install   # Java 25 (Eclipse Temurin)
marlin java           # the Java in use, and whether it's new enough
```

</TabItem>
<TabItem value="sdkman" label="SDKMAN">

[SDKMAN](https://sdkman.io) installs and switches Java versions on macOS, Linux and WSL, like nvm
does for Node:

```bash
curl -s "https://get.sdkman.io" | bash
# open a new terminal, then pick the newest 25 ending in -tem (Eclipse Temurin):
sdk list java
sdk install java 25.0.5.1+2-tem
```

</TabItem>
<TabItem value="homebrew" label="Homebrew">

```bash
brew install --cask temurin@25
```

macOS runs the newest JDK installed unless `JAVA_HOME` says otherwise. If you have a newer one
too, add this to `~/.zshrc`:

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
```

</TabItem>
<TabItem value="windows" label="Windows">

```powershell
winget install --exact --id EclipseAdoptium.Temurin.25.JDK
```

Or download the `.msi` from [Adoptium](https://adoptium.net/temurin/releases/?version=25) and tick
"Set JAVA_HOME" while installing.

</TabItem>
</Tabs>

Open a new terminal, then check:

```bash
java -version         # openjdk version "25..."
```

`marlin java use 25` pins Java 25 for one project in `.sdkmanrc`, the way `.nvmrc` pins Node, and
`marlin java use 25 --global` makes it the default everywhere.

:::tip Coming from Node
| Node | Java |
| --- | --- |
| nvm | SDKMAN |
| `.nvmrc` | `.sdkmanrc` |
| npm and `package.json` | Gradle and `build.gradle.kts` |
| the `packageManager` field | the Gradle wrapper, which pins Gradle's version |
| the npm registry | Maven Central |
:::

## Setup your first project

Create a new project and start it in development mode:

```bash
marlin new payment-service
cd payment-service
cp .env.example .env
marlin dev
```

Running `marlin new` without a name launches an interactive wizard. Useful flags include:

| Flag | Purpose |
| --- | --- |
| `--arch` | Folder layout: `layer` (default), `feature`, `hexagonal`, or `modular`. See [Project layouts](../cli/overview.md#project-layouts). |
| `--server` | HTTP engine: `helidon` (default) or `jdk`. See [HTTP engines](../fundamentals/servers.md). |
| `--db` | Database support (e.g., `--db postgres`). |
| `--features` | Comma-separated capabilities (e.g., `--features security,ai`). |
| `--package` | Base Java package (defaults to `com.example.<app>`). |
| `--minimal` | Minimal skeleton without extra sample files. |

You can set a default package prefix once so every new app uses your organization's namespace:

```bash
marlin defaults set package-prefix com.acme   # marlin new payment-service -> com.acme.paymentservice
```

To rename the base package of an existing project later, see [Renaming the base package](../cli/overview.md#renaming-the-base-package).

Once `marlin dev` is running, open:
- `http://localhost:6275/hello?name=Marlin` — sample endpoint
- `http://localhost:6275/docs` — interactive Swagger UI (OpenAPI)
- `http://localhost:6275/_marlin` — the Black Marlin Dev UI

## Project structure

```text
payment-service/
├── marlin.yml                      # Project manifest read by the CLI
├── AGENTS.md                       # Conventions and commands for AI coding agents
├── build.gradle.kts                # Dependencies (updated by `marlin add` between markers)
├── .env.example                    # Environment variable template
└── src/main/java/com/example/paymentservice/
    ├── Main.java                   # Entry point: Marlin.create(AppModule.class, args).listen()
    ├── AppModule.java              # Root @Module importing feature modules
    └── hello/
        ├── HelloModule.java        # Feature module
        └── HelloController.java    # Sample @Controller
```

### Bootstrapping (`Main.java`)

Every Black Marlin app starts from `Main.java`, passing the root `AppModule` to `Marlin.create(...)`:

```java
package com.example.paymentservice;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.http.Middlewares;

public final class Main {
    public static void main(String[] args) {
        Marlin.create(AppModule.class, args)
            .use(Middlewares.requestLogger())
            .listen();
    }
}
```

## Generate a full resource

Use `marlin g res` (short for `marlin generate resource`) to scaffold a complete feature module:

```bash
marlin g res payments
```

This generates:
- `PaymentsModule` (and imports it into `AppModule`)
- `PaymentsController` (with REST endpoints and access annotations)
- `PaymentsService` and `PaymentsRepository`
- Entity record, request DTOs, and a not-found exception
- A Flyway SQL migration (when Postgres is enabled)
- Integration tests using `@MarlinTest`

Run the test suite with:

```bash
marlin test
```

## Where to go next

- Build a whole app, step by step, in [First steps](first-steps/index.md): a bookmarks API with
  Postgres, validation, accounts, a TypeScript client and a Docker image.
- Learn how routes, parameters, and responses work in [Controllers](../overview/controllers.md).
- Understand dependency injection and `@Provides` factories in [Providers](../overview/providers.md).
- See how module boundaries are enforced at compile time in [Modules](../overview/modules.md).
- Trace how a request flows through middleware, guards, and interceptors in [Request lifecycle](../fundamentals/request-lifecycle.md).
