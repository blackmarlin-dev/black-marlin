# 0017. Deployment files generated from the app's capabilities, never overwriting edits

**Status:** accepted; built · **Date:** 2026-12-18

## Context
Teams want a Dockerfile, a way to run the app's services locally, Kubernetes manifests and a CI
pipeline, and want them to follow the app: adding Redis should add Redis to compose. Generated
files also get edited, and a generator that overwrites edits gets turned off.

Black Marlin 0.x isn't on Maven Central. Apps resolve it from the local Maven repository, so a
build inside Docker or on a CI runner can't find it without help.

## Decision
- `marlin add docker | kubernetes | github-actions | gitlab-ci` writes the files; `marlin new`
  writes the Dockerfile by default (`--no-docker`) and a pipeline with `--ci github|gitlab`.
  Services are read from build.gradle.kts (Postgres, Redis; a table that Kafka and object storage
  join when they exist). `marlin new` gives the Dockerfile only; `marlin add docker` adds
  compose.yaml once the app uses a service.
- Every generated file ends with `# marlin:generated <hash>`. A rerun replaces a file only while
  the hash matches, keeps edited files and says so; `--force` replaces them.
- The image packages `build/install/<name>` on the Temurin 25 JRE: non-root, `prod` profile, a
  bash `/dev/tcp` health check (the image has no curl; Helidon refuses HTTP/1.0, so it speaks
  HTTP/1.1). Building inside Docker waits for Maven Central.
- Kubernetes is Kustomize, plain YAML that `kubectl` applies, rather than a Helm chart: `base/`
  is the app with probes on the existing health endpoints and a drain delay; `overlays/dev` runs
  the services in the cluster; `overlays/prod` expects managed ones. Settings come from
  git-ignored `secrets.env` files whose keys are those of `.env.example`.
- Pipelines build and test on JDK 25 with Docker for Testcontainers, then publish the image on the
  main branch. Until Black Marlin is published they build it from source, given its repository in
  a CI variable.
- `marlin.server.drain-delay` joins the config defaults, so `MARLIN_SERVER_DRAIN_DELAY` overrides
  it like the other server settings.

## Consequences
- The files track the app without trapping edits; the hash line is the only trace of generation.
- Images need `marlin build` first, and CI needs the source-build step, until Maven Central.
- A Helm chart, other CI systems and an Ingress are left to teams for now; Ingress depends on the
  cluster's controller.
