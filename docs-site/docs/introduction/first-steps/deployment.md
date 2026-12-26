---
title: 6. Deployment
---

# 6. Deployment

In this part you build the app, put it in an image, and run it with Postgres in the `prod` profile,
as a server would.

## Build

```bash
marlin build
```

```text
Built build/install/shelf. Run it with build/install/shelf/bin/shelf, or
`marlin start <profile>`.
```

`build/install/shelf` is the whole app: a `lib/` folder of jars and a `bin/shelf` script that
starts it. Any machine with Java 25 runs it. `marlin build --native` makes a single executable
instead, with GraalVM; see [Native images](../../deployment/native-and-aot.md).

## The image

`marlin new` wrote a `Dockerfile` that packages that folder:

```dockerfile title="Dockerfile"
# The app's image. It packages the distribution `marlin build` writes to build/install/shelf:
#
#   marlin build && docker build -t shelf .
#
# Building inside Docker needs Black Marlin from Maven Central, which 0.x isn't on yet.
FROM eclipse-temurin:25-jre

RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY build/install/shelf/ ./
# A training run starts the app once and writes Java's AOT cache, so containers start with its
# classes already loaded and linked. It needs no database or settings and always succeeds.
RUN MARLIN_PROFILE=prod JAVA_OPTS="-XX:AOTCacheOutput=/app/app.aot" /app/bin/shelf --marlin.aot.train=true
USER 10001

# Containers run the prod profile; its settings come from environment variables (see .env.example).
ENV MARLIN_PROFILE=prod \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:AOTCache=/app/app.aot"
EXPOSE 6275
# The image has no curl, so the check speaks HTTP through bash.
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/6275 && printf "GET /health/live HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" >&3 && head -1 <&3 | grep -q " 200 "'
# The launcher execs java, so `docker stop` (SIGTERM) reaches the app and it shuts down gracefully.
ENTRYPOINT ["/app/bin/shelf"]
# marlin:generated 6545d9f4b143358a (rerun `marlin add` to update; edit and it's kept)
```

- The app runs as a user without privileges, on the JRE image, not the JDK.
- A training run at build time writes Java's AOT cache, so containers start with the app's classes
  already loaded and linked. It needs no database.
- The health check calls `/health/live`, and `docker stop` reaches the app, which finishes the
  requests in flight before it exits.

## Run it as in production

`compose.yaml` from part 2 already describes the app beside Postgres. The app's part:

```yaml
  app:
    build: .
    image: shelf:latest
    ports:
      - "${APP_PORT:-6275}:6275"
    env_file:
      - path: .env
        required: false
    environment:
      MARLIN_PROFILE: prod
      DB_URL: jdbc:postgresql://postgres:5432/shelf
      DB_USER: ${DB_USER:-postgres}
      DB_PASSWORD: ${DB_PASSWORD:-postgres}
    depends_on:
      postgres:
        condition: service_healthy
```

Stop `marlin dev` first, since both want port 6275, or set `APP_PORT` in `.env`. Then:

```bash
docker compose up -d --build
```

```text
 Container shelf-postgres-1 Healthy
 Container shelf-app-1 Started
```

```bash
docker compose logs app
```

```text
INFO    marlin.migrations         Database is up to date at version 5

  ◆ Black Marlin 0.1.0  ·  shelf  ·  ready

    listening  http://localhost:6275
    profile    prod
    routes     16 routes · modules style · helidon engine on virtual threads
```

It's the same database as in development, already at version 5. A new database would get all five
migrations here, before the app takes requests.

```bash
curl localhost:6275/health/ready
# {"status":"UP","checks":{"db":{"status":"UP"}}}
curl -i localhost:6275/_marlin
# HTTP/1.1 404 Not Found
```

The `prod` profile differs from `dev` in what it leaves out:

- no Dev UI and no SQL workspace: `/_marlin` doesn't exist;
- no Swagger UI unless you turn it on;
- errors answer without the exception's details, which go to the log;
- settings come from the environment, and the app won't start without the ones it needs.

Without `JWT_SECRET`, for example, the app doesn't start:

```text
JwtAuthenticator needs a key source: issuerUri(...) for tokens from an OIDC identity
provider, jwksUri(...) or publicKey(...), or secret(...) for HS256 tokens this app
issues. In config: auth.issuer-uri or auth.jwt-secret.
```

On a server, set the secrets as environment variables or in your platform's secret store, never
in the image. `marlin secrets` can keep them in git, encrypted; see
[Configuration](../../overview/configuration.md).

When you're done:

```bash
docker compose down
```

## From here to a server

- **Kubernetes and a pipeline:** `marlin add deployment` writes Kubernetes files for dev, staging
  and prod, and a GitHub Actions or GitLab CI pipeline that deploys each branch to its environment.
  See [Deployment](../../deployment/overview.md).
- **Kubernetes only, or a pipeline only:** `marlin add kubernetes`, `marlin add github-actions` or
  `marlin add gitlab-ci`.
- **Health and shutdown:** `/health/live` and `/health/ready` are the probes; see
  [Health and shutdown](../../fundamentals/health-and-shutdown.md).

## What you built

Shelf has accounts, bookmarks per account with rules and unique links, a schema the build checks,
a typed TypeScript client and an image that runs in production. Along the way:

- every route said who may call it, and the build refused the ones that didn't;
- the wiring, the queries and the validation were written as Java at build time, so mistakes
  showed up as build errors;
- the tests ran the app over HTTP, against a Postgres of their own.

Where to go next:

- [Overview](../../overview/controllers.md) goes through controllers, providers, modules,
  middleware, guards and interceptors one at a time.
- [Data](../../data/entities.md) covers relations, keyset paging, soft delete, multi-tenancy and
  encrypted columns.
- [Security](../../security/overview.md) adds roles and permissions, MFA, sign-in with Google or
  GitHub, and API keys.
- [Techniques](../../techniques/scheduler.md) has scheduled jobs, queues, mail, files and
  webhooks.

```bash
git add -A && git commit -m "Ready to deploy"
```
