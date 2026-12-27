---
title: Docker
---

# Docker

`marlin add docker` writes a `Dockerfile` for the app, and a `compose.yaml` that runs the app
with its services once it has any. `marlin new` writes the Dockerfile already, so most apps only
need `compose.yaml`, which comes with the first service.

## Quick start

```bash
marlin build && docker build -t shop .        # the image alone
marlin build && docker compose up --build     # with the services it uses
```

`marlin build` writes the app's distribution to `build/install/shop`, and the image packages it.
Black Marlin 0.x isn't on Maven Central yet, so the image is built from your build rather than
inside Docker.

## The image

The Dockerfile is short enough to read whole. For an app named `shop`, it:

- starts from the Eclipse Temurin 25 JRE image and copies `build/install/shop/` into `/app`;
- runs the app once while the image builds, to save [Java's AOT cache](native-and-aot.md), so
  containers start with its classes already loaded;
- runs as a non-root user (uid 10001), with the `prod` profile and
  `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError`;
- checks `/health/live` every 10 seconds, over bash, since the image has no curl;
- starts `/app/bin/shop`, which replaces itself with Java, so `docker stop` reaches the app and it
  [shuts down gracefully](../fundamentals/health-and-shutdown.md).

The prod profile reads its settings from environment variables: `.env.example` lists them.

## compose.yaml

With Postgres, Redis, MongoDB, Kafka or Consul, `compose.yaml` runs them next to the app, with
health checks the app waits for:

```bash
docker compose up -d postgres redis           # the services, for `marlin dev`
marlin build && docker compose up --build     # everything, as in production
```

The services publish their usual ports, so the `localhost` URLs in `.env` work with
`marlin dev`. Inside compose, the app reaches them by name (`postgres:5432`), and Postgres keeps
its data in a named volume, `postgres-data`. `docker compose down -v` deletes it.

## Configuration

| Variable, in `.env` | Default | What it does |
| --- | --- | --- |
| `APP_PORT` | `6275` | The port the app is published on, on your machine |
| `POSTGRES_PORT`, `REDIS_PORT`, `MONGO_PORT`, `KAFKA_PORT`, `CONSUL_PORT` | each one's usual port | Move a service's port when another program has it |
| `DB_USER`, `DB_PASSWORD` | `postgres` | Postgres's user, for the container and the app alike |

To change the image itself, such as a JVM option or another base image, edit the Dockerfile.
`marlin add docker` keeps an edited file from then on, and says so.

## Testing

Run the image as it runs in production, then ask it whether it's ready:

```bash
marlin build && docker compose up --build -d
curl -s localhost:6275/health/ready
docker compose down
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `./gradlew bootBuildImage`, or Jib | A multi-stage Dockerfile you write | A generated Dockerfile |
| Class Data Sharing, set up by hand | – | Java's AOT cache, trained while the image builds |
| `spring-boot-docker-compose` starts services for you | A `docker-compose.yml` you write | A generated `compose.yaml`, kept up to date by `marlin add` |

## When it fails

**`docker build` before `marlin build`** fails on the copy, because there's no distribution yet:

```text
ERROR: failed to build: failed to solve: failed to compute cache key: failed to
calculate checksum of ref ...: "/build/install/shop": not found
```

Run `marlin build`, then `docker build` again.

**A port is already taken** when `docker compose up` starts a service: set `POSTGRES_PORT` (or
the service's variable) in `.env`, and the URL in `.env` to match.

**The container exits at once.** `docker logs <container>` shows why; usually a setting the prod
profile needs is missing from `.env`, and the error names it.

## Related pages

- [Native images and the AOT cache](native-and-aot.md): what the training run does
- [Kubernetes](kubernetes.md): running the image in a cluster
- [Configuration, profiles and .env](../overview/configuration.md): the settings the image reads
- [Health checks and graceful shutdown](../fundamentals/health-and-shutdown.md)
