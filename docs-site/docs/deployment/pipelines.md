---
title: Pipelines and environments
---

# Pipelines and environments

The pipeline `marlin add github-actions` or `marlin add gitlab-ci` writes builds and tests every
push. `marlin add deployment` makes it deploy too, to an environment per branch.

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
