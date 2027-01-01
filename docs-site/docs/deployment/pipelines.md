---
title: Pipelines and environments
---

# Pipelines and environments

The pipeline `marlin add github-actions` or `marlin add gitlab-ci` writes builds and tests every
push. `marlin add deployment` makes it deploy too, to an environment per branch, through
`k8s/deploy.sh`: a script you can read, and run by hand.

## Quick start

```bash
marlin add deployment
git push -u origin develop staging
```

Then, in the repository's settings, create the `dev`, `staging` and `prod` environments, each
with a `KUBE_CONFIG` secret and the app's settings in `APP_SECRETS`
([below](#settings-per-environment)). Merging into `develop` now deploys dev.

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
marlin add deployment              # GitHub Actions, or the app's pipeline
marlin add deployment gitlab-ci    # GitLab CI
marlin add deployment --dev-branch dev --prod-branch master   # other names
marlin add deployment --flow trunk # main deploys staging, a v* tag deploys prod
marlin remove deployment           # stops deploying; Docker and k8s files stay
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
the first deployment, set these per environment.

### Settings per environment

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

The framework comes from Maven Central. For a version that isn't published, such as one built
from main, the pipeline can build Black Marlin from source first: on GitHub, set the
`MARLIN_REPOSITORY` variable to the black-marlin repository (`owner/name`) and `MARLIN_TOKEN` if
it's private; on GitLab, set `MARLIN_REPOSITORY_URL` to a clone URL. Without them, that step is
skipped.

## Coming from Spring Boot or NestJS

| Spring Boot or NestJS | Black Marlin |
| --- | --- |
| A workflow you write: build, test, push an image, `kubectl apply` or `helm upgrade` | A generated pipeline that runs `k8s/deploy.sh` |
| Rolling back by hand, or with Argo CD | `deploy.sh` rolls back a rollout that doesn't become ready |
| A new image built for each environment | One image per source tree, promoted from staging to prod |

## When it fails

`k8s/deploy.sh` checks the settings before it touches the cluster, and each error names the
fix:

```text
error: no settings for staging. Set APP_SECRETS as a secret of the staging
environment: the lines of ./k8s/overlays/staging/secrets.env.example, filled in.

error: the staging settings (APP_SECRETS) lack: DB_USER DB_PASSWORD. Add them;
./k8s/overlays/staging/secrets.env.example lists every key.
```

The second appears after `marlin add redis` and similar, until the environment's settings get
the new keys.

- **`KUBE_CONFIG isn't set`:** the environment has no kubeconfig secret, or the job runs in
  another environment than the one that has it.
- **`there's no image ...`:** the commit wasn't built by the pipeline, such as one pushed
  straight to `staging` while its build failed. Deploy a commit the pipeline built.
- **`didn't become ready in staging, so it's rolled back`:** the new version wasn't ready
  within `ROLLOUT_TIMEOUT`. `kubectl get pods` and `kubectl logs` on the environment show why;
  see [Kubernetes](kubernetes.md#when-it-fails).

## Related pages

- [Kubernetes](kubernetes.md): the overlays the pipeline applies
- [Docker](docker.md): the image it builds
- [Deployment files](overview.md): every file Black Marlin writes
- [ADR 0068](https://github.com/blackmarlin-dev/black-marlin/blob/main/docs/adr/0068-deployments.md):
  the design, and what's planned
