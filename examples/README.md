# Examples

| Example | Shows | Run |
| --- | --- | --- |
| [first-steps](first-steps) | The app the [First steps](https://blackmarlin.dev/docs/introduction/first-steps/) tutorial builds: Postgres resource, validation, `@Unique`, schema checks, accounts, per-account queries, a TypeScript client, Dockerfile and Compose | `docker compose up -d postgres`, then `./gradlew :examples:first-steps:run --args="--profile=dev"` with `JWT_SECRET` set |
| [hello-modules](hello-modules) | NestJS-style modules, an exported guard, `@Param`/`@Query`/`@Body`, profiles, `.env`, Swagger UI, Dev UI, `TestApp` | `./gradlew :examples:hello-modules:run --args="--profile=dev"` then `/api/users`, `/docs`, `/_marlin` |
| [support-agent](support-agent) | `marlin-ai`: an agent with a tool, an HTTP endpoint, an MCP server at `/mcp`, `FakeChatModel` tests; runs offline without an API key | `./gradlew :examples:support-agent:run --args="--profile=dev"` then `POST /support/ask` |
