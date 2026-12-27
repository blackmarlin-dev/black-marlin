---
title: Kubernetes
---

# Kubernetes

`marlin add kubernetes` writes [Kustomize](https://kustomize.io) files for the app, which
`kubectl` reads without other tools. They run the app the way it's built to run: probes on its
health checks, a drain before it stops, a locked-down container, and an overlay per
environment. Kubernetes is the same on every cloud, so the files work on EKS, AKS, GKE,
DigitalOcean or a cluster of your own.

## Quick start

Try the dev overlay on a local cluster, here [kind](https://kind.sigs.k8s.io):

```bash
marlin add kubernetes
marlin build && docker build -t shop .
kind create cluster --name shop
# the cluster can't pull an image from your machine, so load it in:
kind load docker-image shop:latest --name shop
kubectl apply -k k8s/overlays/dev
kubectl rollout status deployment/shop
kubectl port-forward svc/shop 6275:80
```

`curl localhost:6275/health/ready` then answers from the pod. The dev overlay runs the app's
Postgres and Redis in the cluster too, so nothing else is needed. minikube and Docker Desktop
work the same way, each with its own way to load an image.

To deploy to staging and prod from a pipeline, see [Pipelines and environments](pipelines.md).

## The files

| Folder | What |
| --- | --- |
| `k8s/base` | The app: a Deployment and a Service, labelled `app.kubernetes.io/name: shop` |
| `k8s/overlays/dev` | One replica, and the app's services running in the cluster, for kind, minikube or Docker Desktop. In a workspace, the services run once for every app from `k8s/dev` at its root |
| `k8s/overlays/staging` | Shaped like prod, with one replica; services are your managed or shared ones |
| `k8s/overlays/prod` | Two replicas, with a PodDisruptionBudget that keeps one running during node maintenance |

## The Deployment

- **Probes.** The startup probe asks `/health/live` every 2 seconds, for up to 2 minutes. Then
  the liveness probe asks `/health/live` every 10 seconds, and the readiness probe asks
  `/health/ready` every 5: a pod whose database is down stops getting traffic without being
  restarted. See [Health checks](../fundamentals/health-and-shutdown.md).
- **Stopping.** Readiness turns off as soon as shutdown starts, and `MARLIN_SERVER_DRAIN_DELAY`
  (5s) keeps the app answering while the Service stops sending it traffic. Then requests in
  progress finish, within `terminationGracePeriodSeconds` (30s), so a rollout drops no requests.
- **The container** runs as uid 10001 with a read-only root filesystem, no privilege escalation
  and no Linux capabilities; `/tmp` is an `emptyDir`.
- **Resources.** It requests 250m of CPU and 512Mi of memory, with a 512Mi memory limit. The
  image's `-XX:MaxRAMPercentage=75` sizes the heap from the limit.
- **The Service** listens on port 80 and forwards to the app's port. Other apps call it by its
  name, `http://shop`, which is how [service discovery](../microservices/service-discovery.md)
  finds it.
- With [marlin-ops](../techniques/ops.md), the pods carry `prometheus.io/*` scrape annotations.
  With [gRPC](../microservices/grpc.md#kubernetes), the Service's port is marked HTTP/2.

## Settings and secrets

Each overlay turns `secrets.env` next to it into a Secret, `shop-secrets`, which the pods read
as environment variables. The file is git-ignored. `marlin add kubernetes` fills dev's with the
in-cluster services' addresses, and each overlay's `secrets.env.example` lists the keys (those
of `.env.example`):

```bash
cp k8s/overlays/staging/secrets.env.example k8s/overlays/staging/secrets.env
# fill in DB_URL, DB_USER and DB_PASSWORD for staging's database
```

After `marlin add redis` or another service, `marlin add kubernetes` (or `marlin add deployment`)
adds the new keys to dev's `secrets.env` with the in-cluster addresses, and leaves the lines
already there alone. Staging and prod get them in their `.example` files, for you to fill in.

Kustomize adds a hash of the contents to the Secret's name, so changing a setting rolls the
pods. The staging and prod overlays name no image: [`k8s/deploy.sh`](pipelines.md#deployments)
sets it when it deploys, by digest.

## Configuration

Edit the generated files to change these; `marlin add kubernetes` keeps an edited file.

| What | Where | Default |
| --- | --- | --- |
| Replicas | `replicas:` in each overlay's `kustomization.yaml` | 1 in dev and staging, 2 in prod |
| CPU and memory | `resources` in `k8s/base/deployment.yaml` | 250m and 512Mi requested, 512Mi limit |
| Drain delay | `MARLIN_SERVER_DRAIN_DELAY` in `k8s/base/deployment.yaml` | `PT5S` |
| Shutdown time | `terminationGracePeriodSeconds` | 30 |
| Namespace | `KUBE_NAMESPACE` when deploying, or `namespace:` in an overlay | the kubeconfig's |

## Testing

`kubectl kustomize` renders an overlay without a cluster, to review what would be applied:

```bash
kubectl kustomize k8s/overlays/prod
kubectl diff -k k8s/overlays/prod     # against the cluster, before applying
```

The quick start's kind cluster runs the real thing on your machine. `kind delete cluster --name
shop` removes it.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Manifests or a Helm chart you write | The same | Generated Kustomize overlays |
| Actuator's `/actuator/health/liveness` and `readiness` | `@nestjs/terminus` endpoints | `/health/live` and `/health/ready`, already in the probes |
| `server.shutdown: graceful` and a `preStop` sleep | `enableShutdownHooks()` and a `preStop` sleep | A drain delay and a grace period, already set |
| Spring Cloud Kubernetes for service names | The Service's DNS name | The Service's DNS name, from `service:` on a client |

## When it fails

**An overlay without `secrets.env`** doesn't render:

```text
error: loading KV pairs: env source files: [secrets.env]: evalsymlink failure on
'.../k8s/overlays/staging/secrets.env' : lstat .../secrets.env: no such file or
directory
```

Copy the overlay's `secrets.env.example` to `secrets.env` and fill it in, or deploy with
`k8s/deploy.sh`, which writes it from `APP_SECRETS`.

**`ErrImagePull` in the dev overlay:** the cluster can't find the image you built. Load it into
the cluster (`kind load docker-image shop:latest --name shop`), and build it again after each
change.

**A pod never becomes ready.** `kubectl describe pod` shows the failing probe, and
`kubectl logs deployment/shop` shows why: usually a database the app can't reach, or a setting
missing from `secrets.env`, which the startup error names.

## Related pages

- [Pipelines and environments](pipelines.md): deploying the overlays from CI, with rollbacks
- [Docker](docker.md): the image the Deployment runs
- [Health checks and graceful shutdown](../fundamentals/health-and-shutdown.md)
- [Service discovery](../microservices/service-discovery.md): calling another app by name
- [Workspaces](../fundamentals/workspaces.md#docker-images-and-kubernetes): several apps, one
  dev cluster
