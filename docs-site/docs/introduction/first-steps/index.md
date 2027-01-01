---
title: First steps
sidebar_label: Overview
---

# First steps

Over six short parts you build **Shelf**, a bookmarks API. People register, sign in and save
links, and each person sees only their own. A small TypeScript script then calls it, and at the
end it runs in Docker the way it would in production.

Each part ends with an app that runs and tests that pass. The finished code is
[`examples/first-steps`](https://github.com/blackmarlin-dev/black-marlin/tree/main/examples/first-steps)
in the repository; CI builds and tests it on every change, so the code on these pages works with
the current framework.

| Part | You add | You learn |
| --- | --- | --- |
| [1. Create the app](create-the-app.md) | A project and a route of your own | Modules, controllers, `marlin dev`, tests, deny by default |
| [2. Bookmarks in Postgres](bookmarks-in-postgres.md) | A table and five routes | `marlin g res`, entities, repositories, migrations |
| [3. Validation and errors](validation-and-errors.md) | Rules for what a bookmark holds | Constraints, error bodies, unique values, schema checks |
| [4. Authentication and authorization](authentication-and-authorization.md) | Accounts, and bookmarks per account | `marlin add accounts`, `@Authenticated`, `@CurrentUser` |
| [5. The TypeScript client](typescript-client.md) | A script that signs in and saves a link | `marlin ts-client`, typed calls, token handling |
| [6. Deployment](deployment.md) | An image and a production run | `marlin build`, Docker Compose, the prod profile |

## What you need

- **Java 25** and the **`marlin` CLI**. [Getting started](../getting-started.md) installs both;
  `marlin java` tells you whether the Java you have is new enough.
- **Docker**, from part 2 on. It runs Postgres while you develop, and the tests start their own
  Postgres in it.
- **Node 22.18 or newer**, for part 5 only. It runs TypeScript files without a build step.

You don't need to know Java frameworks. If you know Spring Boot or NestJS, the boxes marked
*Coming from* map their names to Marlin's.

:::note Trying changes from main
Apps get Black Marlin from Maven Central. To try the framework as it is on main, build it once
from a clone and create projects against your local copy:

```bash
git clone https://github.com/blackmarlin-dev/black-marlin && cd black-marlin
./gradlew publishToMavenLocal
export MARLIN_MAVEN_LOCAL=1   # marlin new then reads the framework from ~/.m2
```
:::
