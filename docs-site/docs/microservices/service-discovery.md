---
title: Service discovery
---

# Service discovery

Services that call each other find each other by name, so no address is written into the code or
changes with each environment. The same names work for HTTP clients and gRPC clients:

- in development and tests, from a list in config;
- in a registry, through a discovery module such as [marlin-consul](#consul);
- in Kubernetes, as the Service's DNS name, with nothing to set up.

`marlin contract check` then checks that the calls between them still fit, before either side
deploys: see [Contracts between services](../techniques/http-client.md#contracts-between-services).

## Naming a service

For services you run, an [HTTP client](../techniques/http-client.md) or a [gRPC client](grpc.md) can name the
service instead of giving its URL, or list its instances:

```yaml
marlin:
  clients:
    payments:
      service: payments                # looked up, see below
    ledger:
      urls: [http://10.0.0.5:6275, http://10.0.0.6:6275]
```

gRPC clients take the same keys under `marlin.grpc.clients.<name>`. A client has one of `url`,
`urls` and `service`. A `service` name is looked up in this order:

1. `marlin.discovery.services.<name>`, a list of addresses in config:
   `services: { payments: [http://localhost:6276] }`. Handy in development and tests.
2. A discovery module on the classpath, such as [marlin-consul](#consul), which asks a registry.
3. Kubernetes, when the app runs in a cluster: the name is the Service's address,
   `http://payments`, the Service `marlin add kubernetes` writes for each app. Set
   `marlin.discovery.kubernetes.namespace` for a service in another namespace, and `.port` when
   it doesn't listen on 80. The cluster balances between pods.

If none of these applies, startup fails and names all three.

With several instances, calls go to each in turn. An instance that refuses the connection, times
out, or answers 502, 503 or 504 (`UNAVAILABLE` for gRPC) is skipped for `marlin.discovery.eject-for` (30s), and a retry goes
to another instance. When every instance failed recently, the client still tries the one that's
been skipped longest, so a recovered service is found again. A looked-up list is refreshed every
`marlin.discovery.refresh` (30s); when the registry can't be reached, the client keeps the last
list it had and logs one warning. When it knew no instances at all, such as while a service is
starting, it asks again after a second. Metrics count calls by client; errors and the Dev UI's
call timeline show the instance each call went to.

`Http.builder().urls("ledger", List.of(...))` and `.service("payments", resolver)` do the same for
a client built by hand; a `ServiceResolver` is any function from a name to a list of URLs.

## Several services on one machine

Keep the services in one folder, each a Marlin project, and give their clients `service:` names:

```text
shop/
  orders/       # marlin.clients.payments.service: payments
  payments/
```

`marlin services` in `shop/` (or in one of the services) lists them, each one's dev port, and what
its clients call; `--graph` prints the calls as a Mermaid flowchart for a README or a pull request:

```text
2 services in /home/me/shop:

  orders    http://localhost:6275   orders/    calls payments
  payments  http://localhost:6276   payments/
```

`marlin dev` in `shop/` builds and starts them all. Each gets its own port (the one it asks for,
or the next free one), and each is told where the others are through
`marlin.discovery.services.<name>`, so `service: payments` reaches the payments that's running.
Each line of output starts with the service's name. A change rebuilds and restarts only the
service it's in. `r` restarts all of them, `o` lists their Dev UIs, and `q` stops them all.

## Consul

`marlin add consul` adds marlin-consul, which does two things when `marlin.consul.url` is set:

- **The app registers itself** under `app.name` once it listens, with a check on
  `/health/ready`, and leaves as soon as shutdown starts. During the drain delay callers stop
  picking it while it still answers requests in progress. An instance that crashed is dropped once
  its check has failed for `marlin.consul.check.deregister-after` (1 minute).
- **Clients find services there**: a client with `service: payments` calls the instances of
  `payments` whose checks pass.

```yaml
marlin:
  consul:
    url: ${CONSUL_URL:}                        # empty: off
    token: ${CONSUL_TOKEN:}                    # for a Consul with ACLs
    address: ${CONSUL_SERVICE_ADDRESS:}        # how others reach this app; empty: this machine's address
    # service: orders                          # default app.name
    # tags: [blue, eu]
    # scheme: https                            # when the app serves TLS itself
    # datacenter: dc2
    # register: false                          # only look services up
    # check: { interval: PT10S, timeout: PT5S, deregister-after: PT1M }
```

If the app can't register, it stops with the error, so an instance callers can't find never runs
unnoticed. Tests don't register unless they set `marlin.consul.register: true`. `marlin add docker`
adds a Consul agent in dev mode to `compose.yaml` (its UI is at http://localhost:8500) and points
the app at it. In Kubernetes you usually don't need Consul: service names already work there.
