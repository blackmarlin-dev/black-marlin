---
title: Deployment files
---

# Deployment files

Black Marlin writes the files that build, ship and run your app, from what the app uses.

| Command | Writes |
| --- | --- |
| `marlin add docker` | `Dockerfile`, `.dockerignore`, and `compose.yaml` when the app uses services |
| `marlin add kubernetes` (or `k8s`) | Kustomize files under `k8s/`: the app, a dev overlay, a prod overlay |
| `marlin add github-actions` | `.github/workflows/ci.yml` |
| `marlin add gitlab-ci` | `.gitlab-ci.yml` |
| `marlin add deployment` | What's missing of the above, and a pipeline that [deploys](pipelines.md#deployments) main to staging and `v*` tags to prod |

`marlin new` writes the Dockerfile by default (`--no-docker` leaves it out) and a pipeline with
`--ci github` or `--ci gitlab`; `--deploy kubernetes` adds the Kubernetes files and the deploy jobs. Services come later: once the app has `marlin add postgres` or
`marlin add redis`, run `marlin add docker` and it adds `compose.yaml`. `marlin add postgres` and
`marlin add redis` remind you when the deployment files don't run the new service yet.

In a [workspace](../fundamentals/workspaces.md#docker-images-and-kubernetes), each app has its own Docker and
Kubernetes files, and one pipeline at the root builds an image for every app.

## Rerunning is safe

Every generated file ends with a `# marlin:generated <hash>` line. Running the command again
replaces a file only while it's as Black Marlin wrote it; a file you've edited is kept, and the
command says so. `--force` replaces it anyway, and `--dry-run` shows what would change.
