# 0068. Deployments: from an image to staging and production, in one repository or many

**Status:** accepted (phase 1 and the branch flow before launch; phases 2–6 after) · **Date:** 2026-12-25, amended 2026-12-25 (branches per environment) · **Builds on:** [0017](0017-deployment-files-from-capabilities.md), [0056](0056-workspaces-and-libraries.md), [0024](0024-typed-config-live-values-and-secrets.md)

## Context
`marlin add docker`, `kubernetes`, `github-actions` and `gitlab-ci` write the files that build an
image and describe the app in Kubernetes, and a pipeline that builds, tests and pushes the image
on main. Nothing takes that image any further. Every team then writes the same last step by
hand: get the image onto staging, promote it to production, keep secrets out of git, roll back
when a rollout fails.

Two problems in what exists:
- **Only dev and prod overlays.** Teams test releases somewhere shaped like production before
  they ship. Without a staging overlay, they copy prod and the two drift apart.
- **A workspace's dev overlays clash.** Each app's `k8s/overlays/dev` runs its own StatefulSet
  and Service named `postgres` (likewise `redis`, `kafka`, `mongo`), each with its own
  `POSTGRES_DB`. Applying two apps' dev overlays into one namespace makes the second overwrite
  the first, and only the first app's database is created. compose.yaml had the same problem;
  ADR 0056 fixed it with one compose.yaml at the workspace's root, running each service once with
  a database per app.

Deployment also means different things to different teams: Kustomize or Helm, a pipeline that
pushes or a cluster that pulls (Argo CD), Kubernetes or a single server (Portainer, plain
compose), and one cloud or another. A scaffold can't pick one answer for everyone. It can make
the common answer work out of the box and keep the others one flag away.

## Decision

### Four concerns, chosen separately
| Concern | Question | Default | Options |
| --- | --- | --- | --- |
| Package | What runs? | The Docker image from `marlin add docker`, tagged with the commit | – |
| Describe | What does the app need in each environment? | Kustomize: `k8s/base` and overlays | Helm chart (phase 3); a compose file for one server (phase 4) |
| Deliver | How does a new version get there? | **Push**: the pipeline applies it | **GitOps** with Argo CD (phase 2); Portainer (phase 4) |
| Provision | Where are the cluster, databases and registry? | Not Marlin's job; Marlin lists what the app needs | A Terraform settings file (phase 6) |

`marlin add deployment` puts the default choices together. The commands that exist stay as
building blocks: `marlin add docker` and `marlin add kubernetes` work on their own, as before.

### Environments, one branch each
By default each environment follows a branch, and a change reaches production by being merged
from one to the next:

```
feature/*  ──merge──►  develop  ──merge──►  staging  ──merge──►  main
                          │                    │                   │
                       dev env            staging env          prod env
```

| | Branch (default) | What runs the services | Deployed |
| --- | --- | --- | --- |
| local | any | compose.yaml, or `k8s/overlays/dev` in a local cluster | by hand |
| dev | `develop` | the services in `k8s/overlays/dev` (in a workspace, the root `k8s/dev`): throwaway, in the cluster | every push to the branch |
| staging | `staging` | your managed or shared services | every push to the branch |
| prod | `main` | your managed services | every push to the branch, after approval |

- **Feature branches and pull requests build and test only.** Merging a pull request into
  `develop` deploys dev; merging `develop` into `staging` deploys staging; merging `staging` into
  `main` deploys prod.
- **Branch names are settings.** `marlin add deployment --dev-branch dev --staging-branch release
  --prod-branch master` (or `development`, and so on) records them in marlin.yml as `deploy-branches:
  dev release master`, and the pipeline is written with them. `marlin add deployment` creates the
  missing branches locally from the current commit and prints the `git push` that publishes them;
  it never pushes.
- **dev runs the prod profile too,** with its overlay's in-cluster Postgres, Redis, Kafka or
  MongoDB, so it needs no managed services and exposes no Dev UI. Its settings are dev defaults,
  so `APP_SECRETS` is optional there: without it, `secrets.env.example`'s values are used.
- **staging is shaped like prod, not like dev.** Its overlay runs one replica with no
  PodDisruptionBudget; everything else is the base, the same as prod. It runs the `prod`
  profile: staging differs from prod in its values (URLs, passwords), which come from its
  `secrets.env`, not in a profile of its own.
- **Production gets the image staging tested.** Images are tagged with the commit and with its
  source tree (`git rev-parse HEAD^{tree}`). Merging `staging` into `main` without other changes
  gives `main` the same tree, so the prod job finds the image staging ran and deploys that digest
  instead of building again. When the trees differ (a hotfix merged straight into `main`), the job
  builds the image and says that prod is running a build staging didn't.
- **Approval** for prod uses the CI's own controls: a GitHub environment named `prod` with
  required reviewers, or a manual job on GitLab (protected environments add approvers on paid
  tiers). staging can be given reviewers the same way.
- **Hotfixes** go from a branch off `main` into `main`; then `main` is merged back into `staging`
  and `develop`. The deployment guide shows the commands.
- **Trunk-based teams** keep the flow phase 1 built with `--flow trunk`: every push to main
  deploys staging, and a `v*` tag on a commit main built deploys the same digest to prod. dev is
  then local only.

Environments may share one cluster in separate namespaces (`KUBE_NAMESPACE` per environment) or
use a cluster each (`KUBE_CONFIG` per environment).

### A workspace's dev overlay runs each service once
In a workspace, an app's `k8s/overlays/dev` holds only the app: one replica, its secrets, the
local image. The services move to `k8s/dev` at the workspace's root, which `marlin add kubernetes`
writes and keeps current like the root compose.yaml:
- it includes each app's dev overlay, and runs Postgres, Redis, Kafka and MongoDB once each, for
  whichever apps use them;
- a Job creates each app's Postgres database when it's missing. Its name carries a hash of the
  list of databases, so an app added later gets a new Job (Jobs can't be changed once created);
  finished Jobs delete themselves after ten minutes;
- MongoDB already gives each app its own database by `MONGO_DATABASE`; Redis and Kafka are shared,
  as in compose.yaml.

```bash
marlin build && docker compose --profile apps build   # or docker build in each app
kubectl apply -k k8s/dev
```

Running `marlin add kubernetes` again in a workspace made before this deletes the apps' old
`postgres.yaml`, `redis.yaml` and other service files from their dev overlays, while unedited.
Per-app `k8s/base`, `overlays/staging` and `overlays/prod` stay with each app: each app is
deployed on its own (ADR 0056).

### `marlin add deployment`
```bash
marlin add deployment              # Docker, Kubernetes and a GitHub Actions pipeline that deploys
marlin add deployment gitlab-ci    # the same, with GitLab CI
marlin new shop --deploy kubernetes --ci github
marlin remove deployment           # the pipeline stops deploying; Docker and k8s files stay
```
It writes what's missing (the Dockerfile, the `k8s/` files, the pipeline), records
`deploy: kubernetes` in marlin.yml, and adds the deploy jobs to the pipeline: dev, staging and
prod (staging and prod with `--flow trunk`). In a workspace,
`deploy:` goes in the workspace's marlin.yml, and the one pipeline deploys every app that has a
Dockerfile and a staging overlay. Run in one app, it adds that app; run at the root, every app.

Later commands keep the files in step, as they do now: `marlin add redis` reminds you to rerun
`marlin add kubernetes`, and `marlin add docker` in another app adds it to the pipeline's images
and deployments.

### What the pipeline does
Both pipelines call one script, `k8s/deploy.sh` (at the workspace's root in a workspace), so the
steps are the same in GitHub Actions, in GitLab CI and on your machine:
1. Writes the kubeconfig from `KUBE_CONFIG` (contents or a file path; GitLab file variables pass
   a path).
2. Writes the overlay's `secrets.env` from `APP_SECRETS` (in a workspace, `<APP>_SECRETS`, such
   as `ORDERS_SECRETS`), then **checks it has every key `secrets.env.example` lists**. A missing
   key fails the deployment and names the key and where to set it; an empty one is a warning.
3. Applies the overlay through a temporary kustomization that sets the image to the digest, and
   the namespace when `KUBE_NAMESPACE` is set. A workspace's dev applies the root `k8s/dev` once,
   with every app's image (`orders=<image>@<digest> billing=...`), since its services are shared.
4. Waits for the rollout. **When it fails, it rolls back** (`kubectl rollout undo`) and fails the
   job.

Values are CI secrets scoped to each environment: GitHub environment secrets in `dev`, `staging`
and `prod`, or GitLab CI/CD variables scoped to those environments. Nothing secret is committed;
`secrets.env` stays git-ignored, as now.

A rollback after a good rollout is the previous deployment again: re-run an earlier deploy job,
or `kubectl rollout undo deployment/<app>`.

### Clouds
Kubernetes is the same API on every cloud, so phase 1 works with any of them (EKS, AKS, GKE,
DigitalOcean, Linode, OVH, a cluster of your own) through a kubeconfig whose user is a
ServiceAccount token. What differs from one cloud to another is small, and `--cloud
aws|azure|gcp|digitalocean` adds it in phase 5:
| | AWS | Azure | Google Cloud | DigitalOcean |
| --- | --- | --- | --- | --- |
| CI signs in without stored keys (OIDC) | IAM role | federated identity | Workload Identity Federation | API token |
| Cluster credentials | `aws eks update-kubeconfig` | `az aks get-credentials` | `get-gke-credentials` | `doctl kubernetes cluster kubeconfig save` |
| Registry | ECR | ACR | Artifact Registry | DOCR |
| Secrets in the cluster | External Secrets from Secrets Manager | from Key Vault | from Secret Manager | – |
| Ingress | AWS Load Balancer Controller | Application Routing | GKE Ingress | DO load balancer |

Each cloud's managed container service (ECS on Fargate or App Runner, Azure Container Apps, Cloud
Run) is a target of its own, not a Kubernetes variant; teams that want one ask for it, and it gets
its own phase. Marlin's secret sources for AWS, Vault and the others (ADR 0024) keep working
whatever runs the app.

### One repository or many
| | Workspace (monorepo) | One app per repository |
| --- | --- | --- |
| Deployment files | each app's `k8s/`; the root `k8s/dev` | the app's `k8s/` |
| Pipeline | one, with a job per app | one per repository |
| Secrets | `<APP>_SECRETS` per environment | `APP_SECRETS` per environment |
| Argo CD (phase 2) | one ApplicationSet over `apps/*/k8s/overlays/<env>` | an Application in the repository, or a shared environment repository each app's pipeline updates (`--gitops-repo <url>`) |
| Local dev across services | the root compose.yaml | each repository's compose.yaml runs its own services; other services run from their published images |

A repository with one app is what `marlin new` makes without a workspace, so multirepo needs
nothing special in phase 1. Its one real difference, a separate GitOps environment repository,
comes with Argo CD.

## Phases

1. **Before launch:** the staging overlay; the workspace's `k8s/dev`; `marlin add deployment`,
   `marlin remove deployment` and `marlin new --deploy kubernetes`; push delivery from GitHub
   Actions and GitLab CI with promotion by digest, the secrets check and rollback on a failed
   rollout. Then, also before launch, **the branch flow**: `develop` → dev, `staging` → staging,
   `main` → prod, with configurable branch names, promotion by source tree, dev deployments of
   the dev overlay (a workspace's root `k8s/dev`), and the phase-1 flow kept as `--flow trunk`.
2. **Argo CD:** `--delivery argocd` writes Application or ApplicationSet files; the pipeline's
   last step updates the image in git instead of applying it; `--gitops-repo` for a separate
   environment repository.
3. **Helm:** `--manifests helm` writes a chart with `values-staging.yaml` and `values-prod.yaml`
   instead of Kustomize (never both); the pipeline runs `helm upgrade --install`.
4. **One server:** `--target vm` writes `compose.deploy.yaml` (images only, no build) with
   `.env.staging` and `.env.prod` on each host, delivered by a Portainer stack that follows git
   and a webhook from the pipeline, or by `docker compose` over SSH. The local compose.yaml stays
   one file for your machine.
5. **Clouds:** `--cloud aws|azure|gcp|digitalocean`, as in the table above.
6. **Terraform:** `terraform/app.auto.tfvars.example` with the settings and secrets the app needs,
   and docs on feeding Terraform's outputs into the CI secrets. Starter modules per cloud only if
   asked for.

Also after launch: deploying only the apps a commit changed (with the apps that use a changed
library), which needs reproducible images first; and preview environments, a namespace per open
pull request that's removed when it closes.

## Not doing
- **Three compose files for dev, staging and prod.** Compose is how the apps run on your machine.
  Staging and prod run on a platform with rolling updates, health-based restarts and more than one
  machine; their description is the k8s overlays. Personal changes go in a git-ignored
  `compose.override.yaml`, which compose reads without being told. One server is phase 4's
  separate target, not a copy of the dev file.
- **Generating clusters, networks or databases.** That's the team's infrastructure, and it differs
  in every organisation.
- **A `marlin deploy` command that talks to clusters.** The pipeline deploys; `k8s/deploy.sh` runs
  the same steps by hand when needed.

## Consequences
- A new app can go from `marlin new --deploy kubernetes` to dev on its first push to `develop`,
  once `KUBE_CONFIG` is set; staging and prod follow as it's merged, once their secrets are set.
- The prod overlay no longer names a placeholder registry: the image is set at deploy time.
  Applying it by hand takes `kustomize edit set image` or `k8s/deploy.sh`.
- A workspace's dev cluster gets one database server and a database per app, like its compose.yaml.
- Each later phase is a flag on the same command, so a team that starts with the default can
  move to Argo CD or Helm without starting over.
