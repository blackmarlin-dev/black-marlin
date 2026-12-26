# First steps: Shelf

The app the [First steps](https://blackmarlin.dev/docs/introduction/first-steps/) tutorial builds:
a bookmarks API where people register, sign in and save links, each seeing only their own.

- `src/` — modules, controllers, services, repositories and tests, as the tutorial leaves them
- `src/main/resources/db/migration/` — the five migrations, and `db/schema.json`, the snapshot the
  build checks entities against (`marlin db sync` updates it)
- `web/` — the generated TypeScript client (`marlin ts-client`) and a script that uses it
- `Dockerfile`, `compose.yaml` — the image and a production-like run

Run it from this folder:

```bash
docker compose up -d postgres
export JWT_SECRET=$(openssl rand -base64 48)
../../gradlew :examples:first-steps:run --args="--profile=dev"
```

Then, in another terminal, `cd web && npm start` (Node 22.18 or newer). The tests start their own
Postgres in Docker: `../../gradlew :examples:first-steps:test`.
