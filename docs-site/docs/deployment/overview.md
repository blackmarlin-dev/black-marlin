---
title: Deployment files
---

# Deployment files

Black Marlin writes the files that build, ship and run your app, from what the app uses: the
image, the services next to it, the Kubernetes manifests and the pipeline. They're plain files
in your repository, so you read them, review changes to them, and edit them when you need to.

| Command | Writes |
| --- | --- |
| `marlin add docker` | `Dockerfile`, `.dockerignore`, and `compose.yaml` when the app uses services |
| `marlin add kubernetes` (or `k8s`) | Kustomize files under `k8s/`: the app, and dev, staging and prod overlays |
| `marlin add github-actions` | `.github/workflows/ci.yml` |
| `marlin add gitlab-ci` | `.gitlab-ci.yml` |
| `marlin add deployment` | What's missing of the above, and a pipeline that [deploys](pipelines.md#deployments) each branch to its environment |
| `marlin add native` | The GraalVM plugin, for a [native image](native-and-aot.md#native-images) |

## Quick start

From a new app to a pipeline that deploys it:

```bash
marlin new shop --ci github    # the Dockerfile, and a pipeline that tests
cd shop
marlin add postgres            # deployment files don't run Postgres yet
marlin add deployment          # compose.yaml, k8s/ and the deploy jobs
```

`marlin add deployment` prints what to set before the first deployment: an environment per
branch with a kubeconfig and the app's settings. [Pipelines and environments](pipelines.md)
has the details.

To run the image on your machine first:

```bash
marlin build && docker compose up --build     # the app and Postgres
```

## When each file changes

`marlin new` writes the Dockerfile by default (`--no-docker` leaves it out) and a pipeline with
`--ci github` or `--ci gitlab`; `--deploy kubernetes` adds the Kubernetes files and the deploy
jobs.

Services come later. After `marlin add postgres`, `redis`, `mongo`, `kafka` or `consul`, the
command says which deployment files don't run the new service yet and what to run:
`marlin add docker` for `compose.yaml`, `marlin add kubernetes` for the dev overlay, or
`marlin add deployment` for both. `marlin remove` takes a service out of them again.

In a [workspace](../fundamentals/workspaces.md#docker-images-and-kubernetes), each app has its
own Dockerfile and Kubernetes files, one `compose.yaml` at the root runs every app, and one
pipeline builds an image for every app.

## Rerunning is safe

Every generated file ends with a `# marlin:generated <hash>` line. Running the command again
replaces a file only while it's as Black Marlin wrote it; a file you've edited is kept, and the
command says so. `--force` replaces it anyway, and `--dry-run` shows what would change.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `bootBuildImage` (Buildpacks) or Jib | A Dockerfile you write | A generated `Dockerfile`, with Java's AOT cache |
| Kubernetes manifests or a Helm chart you write | The same | Generated Kustomize overlays, with probes and a drain delay |
| A CI workflow you write | The same | A generated workflow that builds, tests and deploys |
| GraalVM Native Build Tools and Spring AOT | – | `marlin add native`, with metadata from the processor |

## Related pages

- [Docker](docker.md): the image and `compose.yaml`
- [Kubernetes](kubernetes.md): the overlays, and trying them on a local cluster
- [Pipelines and environments](pipelines.md): an environment per branch, and rollbacks
- [Native images and the AOT cache](native-and-aot.md): starting sooner
- [Health checks and graceful shutdown](../fundamentals/health-and-shutdown.md): what the probes ask
