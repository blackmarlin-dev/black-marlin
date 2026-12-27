---
title: Recipes
description: Complete, tested apps for jobs most backends meet - multi-tenancy, Auth0 sign-in, S3 uploads, the outbox with Kafka, and a workspace of services.
---

# Recipes

Each recipe builds one small app from start to finish. The code on each page comes from a real
app built with the `marlin` CLI. Its tests pass against real Postgres, Kafka or S3-compatible
storage in Docker, and the output shown is what the app printed. The reference pages explain
each feature on its own; a recipe shows several of them working together, with the tests and
the errors you'll meet.

| Recipe | What you build | Uses |
| --- | --- | --- |
| [Multi-tenant SaaS API](multi-tenant-saas-api.md) | Notes that each organisation sees only its own, plus a support view across all of them | `@TenantId`, Postgres, JWT claims, audit events |
| [Sign-in with Auth0](auth0-sign-in.md) | An API that accepts Auth0 access tokens and checks their permissions and roles | `auth.issuer-uri`, `@Permission`, signed test tokens |
| [Uploads to S3](uploads-to-s3.md) | Receipts that browsers upload straight to a bucket, with short-lived download links | Presigned URLs, Postgres, a cleanup job, RustFS in tests |
| [The outbox with Kafka](outbox-with-kafka.md) | Orders whose events are sent only if the order is saved, and invoices made once | `@Transactional`, the outbox, consumers, `TestEvents` |
| [A workspace of three services](workspace-of-three-services.md) | A catalog, orders and billing in one repository, run together with `marlin dev` | Workspaces, a shared library, `service:` clients, Kafka |

The recipes build on each other a little: the outbox recipe's orders and invoices become two
services in the workspace recipe, and the Auth0 recipe secures the multi-tenant one. Each page
still starts from `marlin new`, so you can read any one alone.

New to Black Marlin? Start with [First steps](../introduction/first-steps/index.md), which
builds one app step by step and explains each part as it appears.
