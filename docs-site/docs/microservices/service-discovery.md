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

Use a name for every service you run yourself. A third-party API, such as Paystack or GitHub,
keeps its `url`.

## Quick start

In the app that calls, write a client and name the service instead of its address:

```bash
marlin g client payments
```

```yaml
# application.yml
marlin:
  clients:
    payments:
      service: payments
```

Keep both services in one folder and start them together. `marlin dev` tells each where the
others run:

```bash
cd shop          # shop/orders and shop/payments, each a Marlin project
marlin dev
```

In Kubernetes the same name is the Service's address, so nothing changes between environments.

## Naming a service

For services you run, an [HTTP client](../techniques/http-client.md) or a
[gRPC client](grpc.md) can name the service instead of giving its URL, or list its instances:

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
out, or answers 502, 503 or 504 (`UNAVAILABLE` for gRPC) is skipped for
`marlin.discovery.eject-for` (30s), and a retry goes to another instance. When every instance
failed recently, the client still tries the one that's been skipped longest, so a recovered
service is found again. A looked-up list is refreshed every `marlin.discovery.refresh` (30s); when
the registry can't be reached, the client keeps the last list it had and logs one warning. When it knew no instances at all, such as while a service is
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
    address: ${CONSUL_SERVICE_ADDRESS:}        # how others reach it; empty: this machine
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

## Configuration

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.clients.<name>.service` (or `marlin.grpc.clients.<name>.service`) | | The name to look up; a client has one of `url`, `urls` and `service` |
| `marlin.clients.<name>.urls` | | Instances listed by hand |
| `marlin.discovery.services.<name>` | | Addresses for a name, for development and tests; `marlin dev` sets them in a folder of services |
| `marlin.discovery.eject-for` | `30s` | How long a failing instance is skipped |
| `marlin.discovery.refresh` | `30s` | How often a looked-up list is fetched again |
| `marlin.discovery.kubernetes.namespace`, `.port` | the app's, `80` | Where the Service is in Kubernetes |
| `marlin.consul.*` | | [Consul](#consul): `url`, `token`, `address`, `service`, `tags`, `check` |

## Testing

Point the name at [`StubServer`s](../techniques/http-client.md#testing) in the test. This one
checks that a failing instance is skipped and its call retried on the other:

```java
class PaymentsDiscoveryTest {

    @Test
    void aFailingInstanceIsSkipped() {
        try (StubServer down = StubServer.start();
             StubServer up = StubServer.start();
             TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.discovery.services.payments",
                     down.url() + "," + up.url())
                 .start()) {
            down.on("GET", "/items").reply(503);
            up.on("GET", "/items")
                .reply(200, List.of(Map.of("id", "1", "name", "First")));
            PaymentsClient payments = app.get(PaymentsClient.class);

            assertEquals(1, payments.list(20).size());   // either instance first
            assertEquals(1, payments.list(20).size());
            assertEquals(2, up.requests().size());       // the 503 was retried here
        }
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Cloud | NestJS | Black Marlin |
| --- | --- | --- |
| Eureka or Consul client, and `@LoadBalanced` `RestTemplate` or `WebClient` | A transport's host and port in options, or a Consul package | `service: payments` on the client |
| Simple discovery instances in config | Addresses in config | `marlin.discovery.services.payments` |
| Spring Cloud LoadBalancer | Written by hand | Round robin, skipping failing instances |
| Spring Cloud Kubernetes | The Service's DNS name | The Service's DNS name, with nothing to add |
| Docker Compose with several apps | Nx or several terminals | `marlin dev` in a folder of services |

## When it fails

**A name nothing resolves** stops the app at startup:

```text
Couldn't start: The payments client calls the service payments, but nothing
says where it runs. List its addresses in marlin.discovery.services.payments
(such as `[http://localhost:8081]`), add a discovery module such as
marlin-consul, or run in Kubernetes, where payments is the Service's name.
```

**The app can't register with Consul**: it stops with Consul's error. Check
`marlin.consul.url` and `token`, or set `marlin.consul.register: false` to only look services up.

**Every instance is failing.** Calls still try the one skipped longest and fail with its error,
which names the instance; so does the Dev UI's call timeline.

## Related pages

- [Calling other services](../techniques/http-client.md): HTTP clients, retries and contracts
- [gRPC](grpc.md): gRPC clients use the same names
- [Workspaces](../fundamentals/workspaces.md): several apps in one repository
- [Kubernetes](../deployment/kubernetes.md): the Services the names resolve to
