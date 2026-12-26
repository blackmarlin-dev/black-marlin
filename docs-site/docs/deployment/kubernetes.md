---
title: Kubernetes
---

# Kubernetes

`marlin add kubernetes` writes [Kustomize](https://kustomize.io) files, which `kubectl` reads
without other tools:

| Folder | What |
| --- | --- |
| `k8s/base` | The app: a Deployment with startup, liveness (`/health/live`) and readiness (`/health/ready`) probes, a drain delay so the Service stops sending traffic before the app stops, a non-root read-only container, and a Service. With [marlin-ops](../techniques/ops.md), the pods carry `prometheus.io/*` scrape annotations |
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
