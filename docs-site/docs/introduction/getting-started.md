---
sidebar_position: 2
title: Getting started
---

# Getting started

In this guide, you will install the `marlin` CLI, scaffold a new Black Marlin application, explore its structure, and generate your first CRUD resource.

## Prerequisites

- **JDK 25** (final features only—no preview flags required)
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

- Learn how routes, parameters, and responses work in [Controllers](../overview/controllers.md).
- Understand dependency injection and `@Provides` factories in [Providers](../overview/providers.md).
- See how module boundaries are enforced at compile time in [Modules](../overview/modules.md).
- Trace how a request flows through middleware, guards, and interceptors in [Request lifecycle](../fundamentals/request-lifecycle.md).
