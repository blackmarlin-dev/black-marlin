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
| `marlin add deployment` | What's missing of the above, and a pipeline that [deploys](#deployments) main to staging and `v*` tags to prod |

`marlin new` writes the Dockerfile by default (`--no-docker` leaves it out) and a pipeline with
`--ci github` or `--ci gitlab`; `--deploy kubernetes` adds the Kubernetes files and the deploy jobs. Services come later: once the app has `marlin add postgres` or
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

### Faster starts with the AOT cache

While the image builds, the Dockerfile runs the app once in training mode and saves
[Java's AOT cache](https://openjdk.org/jeps/483) to `/app/app.aot`. Containers start with the
classes it recorded already loaded and linked, so a new replica answers sooner. The cache belongs to
the image: it's made with the image's JDK and your jars, so it's rebuilt with every image.

```dockerfile
# After COPY, before USER, so the build can write /app/app.aot:
RUN MARLIN_PROFILE=prod JAVA_OPTS="-XX:AOTCacheOutput=/app/app.aot" /app/bin/my-api --marlin.aot.train=true
# And in the ENV line:
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:AOTCache=/app/app.aot"
```

Training (`--marlin.aot.train=true`, or `MARLIN_AOT_TRAIN=true`) wires the app, starts it on a
free local port, sends it a few hundred requests to `/health/live`, and exits. It runs no
migrations, no `onStart` and no one-off command, and the build has none of production's
settings, so a `${VAR}` that isn't set reads as empty. A feature that still can't install is left
out. If wiring still fails, training keeps the classes loaded up to that point and trains a bare app
on the same engine instead. Training always exits 0, so the image still builds.

If you set `JAVA_OPTS` yourself (in Kubernetes, say), keep `-XX:AOTCache=/app/app.aot` in it. If a
cache doesn't match the JVM or the jars, Java warns and starts without it.

## Native images

A native image compiles the app ahead of time into one executable, with no JVM to start. It
starts sooner and uses less memory than the JVM, at the cost of a longer build and an executable
for one operating system and CPU.

```bash
marlin add native            # the GraalVM plugin, and marlin-native on the native-image classpath
marlin build --native        # writes build/native/nativeCompile/<name>
```

The build needs [GraalVM](https://www.graalvm.org) for JDK 25, in `GRAALVM_HOME` (or `JAVA_HOME`):
for example `sdk install java 25.0.1-graalce`. `marlin build --native` says so when it can't find
`native-image`.

A native image keeps only the classes, reflection and resources it can see being used. Black
Marlin lists what it needs, so you don't:

- The annotation processor registers every record, enum and sealed type your routes, services,
  clients, Kafka events and queue jobs send or receive as JSON. It writes them to
  `META-INF/native-image/marlin/<package>/reachability-metadata.json` at compile time.
- Each Marlin module lists what it reads itself, such as `application-<profile>.yml` and the Dev UI's
  files.
- `marlin-native` brings Helidon's GraalVM extension. It's on the native-image classpath only, so
  the JVM build and its Docker image don't carry it.

A library you add that reads classes by reflection may need its own metadata. If the native app
reports a missing class, record what the JVM build uses with GraalVM's tracing agent and keep the
result in `src/main/resources/META-INF/native-image/`. The agent comes with GraalVM, so run the app
on GraalVM's Java, use the part that failed, and stop it:

```bash
JAVA_HOME="$GRAALVM_HOME" \
JAVA_OPTS="-agentlib:native-image-agent=config-output-dir=src/main/resources/META-INF/native-image/app" \
  build/install/my-api/bin/my-api
```

The Dockerfile `marlin add docker` writes runs the JVM build with its AOT cache. The executable
`marlin build --native` writes on a Mac is a macOS program, so for a Linux container build it on
Linux: in CI, or in GraalVM's `native-image` container image.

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
| `k8s/overlays/dev` | One replica, and Postgres and Redis running in the cluster for a development cluster (kind, minikube, Docker Desktop). In a workspace, the services run once for every app from `k8s/dev` at its root |
| `k8s/overlays/staging` | Shaped like prod, with one replica; services are your managed or shared ones |
| `k8s/overlays/prod` | Two replicas with a PodDisruptionBudget; services are your managed ones |

```bash
marlin build && docker build -t my-api .
kubectl apply -k k8s/overlays/dev
```

Settings come from `secrets.env` in each overlay, turned into a Secret. They're git-ignored:
`marlin add kubernetes` fills the dev one with the in-cluster services' addresses, and
`secrets.env.example` lists the keys (those of `.env.example`) for staging and prod. The staging
and prod overlays name no registry: the image is set when it's deployed, by its digest.

## Deployments

`marlin add deployment` makes the pipeline deploy the app, an environment per branch. A change
reaches production by being merged from one branch to the next:

```
feature/*  ──merge──►  develop  ──merge──►  staging  ──merge──►  main
                          │                    │                   │
                       dev env            staging env          prod env
```

| A push to | Deploys | To |
| --- | --- | --- |
| a feature branch, or a pull request | nothing: it builds and runs the tests | – |
| `develop` | the app, with the throwaway Postgres, Redis and the rest of its dev overlay | dev |
| `staging` | the image of that commit | staging, shaped like prod |
| `main` | the image staging ran, when `main`'s source tree is the same | prod, after approval |

```bash
marlin add deployment              # GitHub Actions, or the pipeline the app already has
marlin add deployment gitlab-ci    # GitLab CI
marlin add deployment --dev-branch dev --prod-branch master   # other branch names
marlin add deployment --flow trunk # main deploys staging, a v* tag deploys prod
marlin remove deployment           # the pipeline stops deploying; Docker and k8s files stay
```

An image is built once per source tree. When merging `staging` into `main` changes nothing else,
`main` has the same tree, and prod gets the image staging ran rather than a new build. A hotfix
merged straight into `main` is built, and the job says that prod runs a build staging didn't. After
a hotfix, merge `main` back into `staging` and `develop`:

```bash
git switch -c fix/login main     # fix, then open a pull request into main
git switch staging && git merge main && git push
git switch develop && git merge staging && git push
```

`marlin add deployment` creates the `develop` and `staging` branches from the current commit when
they're missing, and prints the `git push` that publishes them; it never pushes. Branch names take
letters, digits, `.`, `_` and `-`, since each is also an image tag. dev, staging and prod can share
a cluster in three namespaces (`KUBE_NAMESPACE` per environment), or each have their own
(`KUBE_CONFIG` per environment). With `--flow trunk`, a push to main deploys staging, a `v*` tag
deploys the same image to prod, and dev is only on your machine.

It writes what's missing of the Dockerfile, the `k8s/` files and the pipeline, records
`deploy: kubernetes` in `marlin.yml`, and adds `k8s/deploy.sh`, which both pipelines run. Before
the first deployment, set these per environment:

| | GitHub Actions | GitLab CI |
| --- | --- | --- |
| Where | Settings > Environments: `dev`, `staging` and `prod` | Settings > CI/CD > Variables, scoped to each environment |
| `KUBE_CONFIG` | secret: a kubeconfig whose user may deploy there | File variable |
| `APP_SECRETS` | secret: the lines of `k8s/overlays/<env>/secrets.env.example`, filled in. Optional for dev, which otherwise uses its example's values | File variable |
| `KUBE_NAMESPACE` | variable, when the kubeconfig's namespace isn't the one | variable |
| Approval for prod | required reviewers on the `prod` environment | the prod job starts when someone runs it |

`k8s/deploy.sh` then, for each deployment:

1. checks the settings have every key `secrets.env.example` lists, and names any that's missing;
2. applies the overlay with the image's digest (and the namespace);
3. waits for the rollout, and **rolls back** when the new version doesn't become ready within
   `ROLLOUT_TIMEOUT` (300s by default; a variable like `KUBE_NAMESPACE`).

It runs by hand too, with your current kubectl context and the overlay's own `secrets.env`:

```bash
sh k8s/deploy.sh . my-api staging ghcr.io/acme/my-api:<commit>
```

To go back to an earlier version after a good rollout, re-run that version's deploy job, or
`kubectl rollout undo deployment/my-api`. On GitHub, the cluster pulls images from `ghcr.io`:
make the package public, or give the cluster an image pull secret.

Kubernetes is the same on every cloud, so this works with EKS, AKS, GKE, DigitalOcean or a
cluster of your own, through a kubeconfig whose user is a ServiceAccount. Signing in to a cloud
without stored keys, Argo CD, Helm and single servers with Portainer are planned
([ADR 0068](https://github.com/blackmarlin-dev/black-marlin/blob/main/docs/adr/0068-deployments.md)).

In a workspace, run `marlin add deployment` at the root. Its one pipeline deploys every app with a
Dockerfile and a staging overlay, each with its own settings: `ORDERS_SECRETS` for `apps/orders`,
and so on. dev applies the root `k8s/dev` once, with every app's image, since its services run
once for all of them:

```bash
sh k8s/deploy.sh --workspace-dev ghcr.io/acme/shop <commit> orders billing
```

## CI

The GitHub Actions workflow and the GitLab pipeline build and test every push and pull request on
JDK 25, with Docker available for the Testcontainers tests. On the main branch, when the project
has a Dockerfile, they also build the image and push it: to `ghcr.io/<owner>/<repo>` on GitHub, to
the project's registry on GitLab.

Until Black Marlin is on Maven Central, the pipeline builds it from source first. On GitHub, set
the `MARLIN_REPOSITORY` variable to the black-marlin repository (`owner/name`) and `MARLIN_TOKEN`
if it's private; on GitLab, set `MARLIN_REPOSITORY_URL` to a clone URL.
