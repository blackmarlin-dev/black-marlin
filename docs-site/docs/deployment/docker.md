---
title: Docker
---

# Docker

`marlin add docker` writes a `Dockerfile` for the app, and a `compose.yaml` that runs its
services once the app has any.

## The image

```bash
marlin build && docker build -t my-api .
```

The Dockerfile packages the distribution `marlin build` writes to `build/install/<name>`, on the
Eclipse Temurin 25 JRE image. It runs as a non-root user (uid 10001) with the `prod` profile,
`-XX:MaxRAMPercentage=75`, and a health check on `/health/live`. The launcher replaces itself with
Java, so `docker stop` reaches the app and it [shuts down gracefully](../fundamentals/health-and-shutdown.md).
Black Marlin 0.x isn't on Maven Central yet, so the image is built from your build rather than
inside Docker.

## compose.yaml

With Postgres or Redis, `compose.yaml` runs them next to the app, with health checks the app waits
for:

```bash
docker compose up -d postgres redis           # the services, for `marlin dev`
marlin build && docker compose up --build     # everything, as in production
```

The services publish their usual ports, so the `localhost` URLs in `.env` work with `marlin dev`.
Values come from `.env`; move the ports on your machine with `APP_PORT`, `POSTGRES_PORT` and
`REDIS_PORT` there. Inside compose, the app reaches the services by name (`postgres`, `redis`).
