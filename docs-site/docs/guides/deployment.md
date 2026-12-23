---
title: Docker, Kubernetes and CI
---

# Docker, Kubernetes and CI

Black Marlin writes the files that build, ship and run your app, from what the app uses.

| Command | Writes |
| --- | --- |
| `marlin add docker` | `Dockerfile`, `.dockerignore`, and `compose.yaml` when the app uses services |
| `marlin add kubernetes` (or `k8s`) | Kustomize files under `k8s/`: the app, a dev overlay, a prod overlay |
| `marlin add github-actions` | `.github/workflows/ci.yml` |
| `marlin add gitlab-ci` | `.gitlab-ci.yml` |

`marlin new` writes the Dockerfile by default (`--no-docker` leaves it out) and a pipeline with
`--ci github` or `--ci gitlab`. Services come later: once the app has `marlin add postgres` or
`marlin add redis`, run `marlin add docker` and it adds `compose.yaml`. `marlin add postgres` and
`marlin add redis` remind you when the deployment files don't run the new service yet.

In a [workspace](workspaces.md#docker-images-and-kubernetes), each app has its own Docker and
Kubernetes files, and one pipeline at the root builds an image for every app.

## Rerunning is safe

Every generated file ends with a `# marlin:generated <hash>` line. Running the command again
replaces a file only while it's as Black Marlin wrote it; a file you've edited is kept, and the
command says so. `--force` replaces it anyway, and `--dry-run` shows what would change.

## The image

```bash
marlin build && docker build -t my-api .
```

The Dockerfile packages the distribution `marlin build` writes to `build/install/<name>`, on the
Eclipse Temurin 25 JRE image. It runs as a non-root user (uid 10001) with the `prod` profile,
`-XX:MaxRAMPercentage=75`, and a health check on `/health/live`. The launcher replaces itself with
Java, so `docker stop` reaches the app and it [shuts down gracefully](health-and-shutdown.md).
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

## Kubernetes

`marlin add kubernetes` writes [Kustomize](https://kustomize.io) files, which `kubectl` reads
without other tools:

| Folder | What |
| --- | --- |
| `k8s/base` | The app: a Deployment with startup, liveness (`/health/live`) and readiness (`/health/ready`) probes, a drain delay so the Service stops sending traffic before the app stops, a non-root read-only container, and a Service. With [marlin-ops](ops.md), the pods carry `prometheus.io/*` scrape annotations |
| `k8s/overlays/dev` | One replica, and Postgres and Redis running in the cluster for a development cluster (kind, minikube, Docker Desktop) |
| `k8s/overlays/prod` | Two replicas with a PodDisruptionBudget; services are your managed ones |

```bash
marlin build && docker build -t my-api .
kubectl apply -k k8s/overlays/dev
```

Settings come from `secrets.env` in each overlay, turned into a Secret. Both are git-ignored:
`marlin add kubernetes` fills the dev one with the in-cluster services' addresses, and
`secrets.env.example` lists the keys (those of `.env.example`) for prod. Set the image in
`k8s/overlays/prod/kustomization.yaml` to your registry.

## CI

The GitHub Actions workflow and the GitLab pipeline build and test every push and pull request on
JDK 25, with Docker available for the Testcontainers tests. On the main branch, when the project
has a Dockerfile, they also build the image and push it: to `ghcr.io/<owner>/<repo>` on GitHub, to
the project's registry on GitLab.

Until Black Marlin is on Maven Central, the pipeline builds it from source first. On GitHub, set
the `MARLIN_REPOSITORY` variable to the black-marlin repository (`owner/name`) and `MARLIN_TOKEN`
if it's private; on GitLab, set `MARLIN_REPOSITORY_URL` to a clone URL.
