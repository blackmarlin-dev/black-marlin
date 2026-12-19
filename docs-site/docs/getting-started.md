---
sidebar_position: 2
title: Getting started
---

# Getting started

## Requirements

- JDK 25
- Docker, for a database in `marlin dev` and in tests (optional)

## Install the CLI

```bash
# macOS and Linux
brew install blackmarlin-dev/tap/marlin
# or, without Homebrew: downloads the release for your machine and checks its checksum
curl -fsSL https://blackmarlin.dev/install.sh | sh
# or, with Rust installed
cargo install marlin-cli
```

On Windows, download `marlin-x86_64-pc-windows-msvc.zip` from
[the releases](https://github.com/blackmarlin-dev/black-marlin/releases) and put `marlin.exe` on
your `PATH`. Check it with `marlin --version`. Apps get the framework from Maven Central.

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

Without `--package`, the app goes under `com.example`. Set your own prefix once and every new app
uses it:

```bash
marlin defaults set package-prefix com.acme   # marlin new payment-service → com.acme.paymentservice
```

To change an existing app's package, see [renaming the base package](guides/cli.md#renaming-the-base-package).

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
