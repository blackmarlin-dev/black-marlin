---
sidebar_position: 2
title: Getting started
---

# Getting started

## Requirements

- JDK 25
- The `marlin` CLI (build it from `cli/` with `cargo build --release` until releases are published)

Black Marlin 0.x isn't on Maven Central yet. In the black-marlin repository, run:

```bash
./gradlew publishToMavenLocal
```

## Create an app

```bash
marlin new payment-service
cd payment-service
cp .env.example .env
marlin dev
```

`marlin new` without a name starts a short wizard. Useful flags: `--arch` (folder layout: `layer`,
the default, `feature`, `hexagonal` or `modular`; see [the CLI guide](guides/cli.md#project-layouts)),
`--server jdk` (the JDK's built-in server instead of Helidon; see [HTTP servers](guides/servers.md)), `--db postgres`,
`--features security,ai`, `--package com.acme.payments`, `--minimal`.

Open:

- http://localhost:8080/hello?name=Marlin
- http://localhost:8080/docs: Swagger UI
- http://localhost:8080/_marlin: the Dev UI

## What you got

```text
payment-service/
├── marlin.yml                      # project file the CLI reads
├── AGENTS.md                       # conventions for AI coding agents
├── build.gradle.kts                # edited by `marlin add` between marker comments
├── .env.example
└── src/main/java/com/example/paymentservice/
    ├── Main.java                   # Marlin.create(AppModule.class, args).listen()
    ├── AppModule.java              # the root module
    └── hello/
        ├── HelloModule.java
        └── HelloController.java
```

## Add a feature

```bash
marlin g res payments
```

This writes a module, controller, service, repository, entity, request DTOs, a not-found exception,
a migration and a test, and imports `PaymentsModule` into `AppModule`. Run `marlin test`.
