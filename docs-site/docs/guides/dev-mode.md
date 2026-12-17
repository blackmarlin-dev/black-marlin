---
title: Dev mode, Swagger and the Dev UI
---

# Dev mode, Swagger and the Dev UI

`marlin dev` builds the app, runs it with the `dev` profile and restarts it when a file under
`src/` changes.

In the `dev` profile:

| URL | What |
| --- | --- |
| `/docs` | Swagger UI, bundled (no CDN), generated from compile-time route metadata |
| `/openapi.json` | The OpenAPI 3.1 spec |
| `/_marlin` | Dev UI: routes, effective config with sources, links |
| `/health`, `/health/live`, `/health/ready` | Always on; see [health](health-and-shutdown.md) |

Error responses include the exception detail in `dev` and `test`, never in other profiles.

Outside `dev`, enable OpenAPI explicitly:

```yaml
marlin:
  openapi:
    enabled: true   # /openapi.json
    ui: true        # /docs
```

`marlin-dev` should be `runtimeOnly` and is meant for development; leave it out of production
images.

## Coming next

In-JVM live reload (class-loader swap), Dev Services (PostgreSQL started automatically in a
container when no URL is configured), continuous testing and a fuller Dev UI.
