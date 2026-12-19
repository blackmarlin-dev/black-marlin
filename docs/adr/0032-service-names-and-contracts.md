# 0032. Service names, discovery and contracts between services

**Status:** accepted, built · **Date:** 2026-12-19

## Context
An app calls another service through an `@HttpClient("payments")` interface (ADR 0018), whose
`marlin.clients.payments.url` is one fixed address. That's enough behind a load balancer or a
Kubernetes Service, but not when:

- instances are addressed one by one (VMs, Nomad, bare metal), with no balancer in front;
- addresses change and live in a registry such as Consul;
- a team runs several services on a laptop and edits URLs by hand to point them at each other.

The harder problem isn't finding a service, it's calling one that changed. `payments` renames a
route or makes a field required, `orders` still sends the old request, and nothing fails until
both run. Each Marlin app's metadata already lists its routes; its `@HttpClient` interfaces say
what it calls. Nobody compares the two.

What others do:
- Spring Cloud: Eureka or Consul, `@LoadBalanced` clients, Spring Cloud Contract for contracts
  (written by hand, in a DSL, run as tests).
- Quarkus: SmallRye Stork with `stork://payments` URLs and Consul, Kubernetes or static lists.
- Kubernetes apps: DNS names and the Service's balancing; no client-side discovery.
- Pact: consumer-driven contracts recorded from tests and checked against the provider, through
  a broker.

The earlier discussion settled the direction: no Eureka-style registry of our own (Kubernetes
already discovers services, and two registries disagree), names in clients, registration only
where there's no platform to do it, and contracts checked from what the build already knows.

## Decision

### D1. Clients call service names
A client's settings take one of:

```yaml
marlin:
  clients:
    github:
      url: https://api.github.com          # a fixed address, as now
    payments:
      service: payments                    # a service name, resolved below
    ledger:
      urls: [http://10.0.0.5:8080, http://10.0.0.6:8080]   # instances, balanced by the client
```

A service name becomes addresses through the app's `ServiceResolver`, an interface in
marlin-client (`List<URI> instances(String service)`), chosen in this order:

1. `marlin.discovery.services.<name>`: a list of addresses in config (for `marlin dev`, tests, and
   small setups).
2. A `ServiceResolver.Factory` on the classpath that returns a resolver for the app's config,
   found with `ServiceLoader` like a `Feature`, such as marlin-consul's. (Clients are built from
   config alone, so a provider in a module couldn't reach them without changing every wiring.)
3. Kubernetes, when the app runs in a cluster (`KUBERNETES_SERVICE_HOST` is set):
   `http://<name>`, the Service `marlin add kubernetes` writes; the cluster balances.
   `marlin.discovery.kubernetes.namespace` and `.port` change the address.
4. Otherwise startup fails, naming the three ways to give the service an address.

With several instances, the client spreads calls round-robin. An instance that refuses the
connection, times out or answers 502/503/504 is skipped for `marlin.discovery.eject-for` (30s), and
a retry goes to another instance. Resolved lists are cached and refreshed every
`marlin.discovery.refresh` (30s); a failed refresh keeps the last list. Metrics count calls by client;
errors and the Dev UI show the instance that answered.

### D2. marlin-consul
A new module for apps that run where nothing else discovers them:
- `ConsulResolver`: healthy instances from Consul's health API, refreshed like any resolver.
- Registration: on start, the app registers itself (`app.name`, its address and port, an HTTP
  check on `/health/ready`, tags from config) and deregisters during graceful shutdown, before the
  server stops (ADR 0011). A token from `marlin.consul.token` (a `Secret`).
- `marlin add consul` adds the module, its settings and a Consul container in compose.

It's one module, so etcd, Nacos or Eureka can be added the same way if teams ask.

### D3. Contracts
The processor adds each `@HttpClient` to the metadata: its name and, per method, the HTTP
method, path, parameters, body record and return type, with the records' fields.

`marlin contract check` compares this app's clients with the services they call:

```yaml
# marlin.yml
services:
  payments:
    contract: ../payments                  # a Marlin project folder
  ledger:
    contract: https://ledger.internal/openapi.json   # or an OpenAPI file or URL, any framework
```

For each client method, it fails when the service:
- has no route with that method and path (placeholders compared by position, not name);
- needs a query or header parameter the client doesn't send;
- needs a body field the client's record doesn't have, or the client sends no body;
- names a different type for a field both sides have (a string for a number, an object for a
  list).

It warns when the client reads a response field the service doesn't send (it would arrive as
null). Each problem names the client method, the route, and the fix on each side.

The same command checks the other direction when the provider lists its consumers
(`consumers: { orders: ../orders }`), so the provider's CI catches a breaking change before
deploying it. Exit status is non-zero on failure, for CI. A Marlin folder is read from its
compiled metadata (built first when stale); anything else from OpenAPI 3.

### D4. Several services in development
- `marlin services` in a folder holding several Marlin projects lists them, the clients each has,
  and which service each client calls (`--graph` writes Mermaid).
- `marlin dev` in that folder starts every project on its own free port, sets
  `marlin.discovery.services.<name>` for each so the clients find each other, and prefixes each
  line of output with the service's name. Keys act on all of them (`r` restarts all, `q` stops
  all).

### Order
1. D1 in marlin-client, with the metadata for D3, docs and tests.
2. D3, `marlin contract check`, with CLI tests on fixed metadata and OpenAPI documents, and an
   e2e step with two generated apps.
3. D2, marlin-consul, tested against Consul in Docker.
4. D4, `marlin services` and `marlin dev` with several projects.

## Not doing
- A registry server of our own.
- Client-side discovery inside Kubernetes: the Service already balances, and the cluster knows
  which pods are ready.
- Recording contracts from test runs (Pact) or a contract broker: both sides' code already says
  what they send and expect.
- Comparing response status codes or error bodies; only routes, parameters and fields.

## Consequences
- `url` keeps working; `service` and `urls` are additions.
- A breaking change between Marlin services, or from any service with an OpenAPI document, fails
  `marlin contract check` in CI instead of in production.
- The metadata grows by the app's clients.

## As built
- **D1** is in marlin-client (`ServiceResolver`, `Instances`, `Http.Builder.urls/service`). A
  client that knew no instances asks again after a second rather than waiting for the refresh, so
  a service that has just started is found quickly. Clients are in the metadata as `clients`.
- **D3** is `cli/src/contract.rs` (`marlin contract check`, MCP `marlin_contract_check`). It also
  fails on JSON sent to a `@Form` route and compares enum constants in both directions. A
  "Closest:" route is suggested only when it shares the first path segment. An OpenAPI source
  must be JSON; YAML gets an error naming the fix.
- **D2** is marlin-consul. Core gained two hooks for it, `MarlinApp.afterListen` (run once the app
  is ready, with the running app and its port) and `MarlinApp.onShutdown` (run as readiness goes
  down, before the drain delay), both in the engine contract. The token is masked by its name.
  Registration is off in the test profile unless `marlin.consul.register` is true. If the app
  can't register, it stops with the error. `marlin add consul` adds the module and settings
  (`CONSUL_URL` empty means off), and `marlin add docker` runs a dev-mode agent in compose. The
  Kubernetes overlays don't run Consul, since service names already work there. Tested against
  `hashicorp/consul:1.22` in Docker.
- **D4** is `cli/src/services.rs` (`marlin services [--graph]`, MCP `marlin_services`) and
  `run::start_all`. Calls come from `marlin.clients.<name>` in each project's dev config:
  `service:` names, or a `localhost` URL at another project's port. Other URLs are shown by host.
  `marlin dev` in the folder (or with `--project` pointing at it) gives each service the port it
  asks for or the next free one, and prefixes output lines. A change rebuilds only that service.
  `r` restarts all, `o` lists the Dev UIs, and `q` stops all. Tried with two generated apps where
  orders called payments by name on moved ports.

