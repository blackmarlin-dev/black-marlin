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
| `/_marlin` | Dev UI: the SQL recent requests ran, routes, effective config with sources, links |
| `/health`, `/health/live`, `/health/ready` | Always on; see [health](health-and-shutdown.md) |

Error responses include the exception detail in `dev` and `test`, never in other profiles.

Outside `dev`, enable OpenAPI explicitly:

```yaml
marlin:
  openapi:
    enabled: true   # /openapi.json
    ui: true        # /docs
```

## The query timeline

The Dev UI's **Queries** section lists the last 50 requests, newest first, with their status,
time and how many SQL statements they ran. Open one to see each statement in order: a bar for
when it started and how long it took, the rows it read or changed, and the SQL with `?`
placeholders (values are never shown). A statement that ran three or more times in one request is
marked as a likely loop, the pattern [`@QueryBudget`](data.md#query-budgets) catches in tests:

```text
GET /books/authors-in-a-loop · likely a loop          200   11.9 ms   16 statements
  These statements ran again and again. A query per row is usually a loop: load the rows
  together, with a result shape or = any(?).
  • 5 times: select id, name from authors where id = any(?) order by id
```

Requests to Black Marlin's own routes (`/_marlin`, `/docs`, `/health`) aren't listed. Press
**Refresh**, or switch back to the tab, to load newer requests. The list lives in memory and
starts empty when the app restarts. `GET /_marlin/api/queries` returns the same data as JSON.

`marlin-dev` should be `runtimeOnly` and is meant for development; leave it out of production
images.

## Coming next

In-JVM live reload (class-loader swap), Dev Services (PostgreSQL started automatically in a
container when no URL is configured), continuous testing, and more of the app in the Dev UI.
