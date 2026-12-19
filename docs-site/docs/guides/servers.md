---
title: HTTP servers
---

# HTTP servers

Marlin runs your app on one of two HTTP engines. Your controllers, guards, interceptors, tests and
config are the same on both: the engine only carries bytes, and Marlin's pipeline does the rest.

| Engine | Module | Use it for |
| --- | --- | --- |
| `helidon` | `marlin-server-helidon` | Production. [Helidon WebServer](https://helidon.io) 4, built for virtual threads. The default for `marlin new` |
| `jdk` | `marlin-server-jdk` | Tests, dev tools and tiny services. The JDK's built-in server, with no dependencies |

Both run one virtual thread per request, so handlers are plain blocking code on either engine.

## Choosing one

`marlin new` uses Helidon. Pass `--server jdk` for the JDK server, or answer the wizard's
"HTTP server" question:

```bash
marlin new billing-api                 # Helidon
marlin new tiny-tool --server jdk      # the JDK server
```

The engine is a dependency in `build.gradle.kts`. To switch an existing app, change that line:

```kotlin
implementation("dev.blackmarlin:marlin-server-helidon")   // or marlin-server-jdk
```

The startup banner shows the engine in use:

```
    routes     9 routes · modules style · helidon engine on virtual threads
```

## Both on the classpath

If both modules are on the classpath, Helidon is used. Set `marlin.server.engine` to choose
explicitly, for example to keep the JDK server in tests:

```yaml
# application-test.yml
marlin:
  server:
    engine: jdk
```

If you name an engine that isn't on the classpath, the app doesn't start, and the error lists the
engines that are available and the dependency to add.

## What each engine supports

| Feature | `jdk` | `helidon` |
| --- | --- | --- |
| HTTP/1.1, keep-alive, graceful shutdown | Yes | Yes |
| Streamed request and response bodies, Range requests | Yes | Yes |
| TLS and mTLS | Planned | Planned |
| Server-sent events | Planned | Planned |
| [gRPC](grpc.md), and HTTP/2 for routes | No | Yes, with marlin-grpc |
| WebSockets | No | Planned |

Marlin builds the APIs for these features (`@Sse`, WebSocket gateways, `@GrpcService`), and each
engine serves the protocols it supports. If an app uses a feature its engine can't serve, it
doesn't start, and the error tells you to switch to `marlin-server-helidon`. See ADR 0013 in the
repository for the plan.

## Costs

Helidon adds about 3 MB of jars, and some startup time and memory compared with the JDK server.
`benchmarks/engines/run.sh` in the repository measures startup, memory, throughput and latency
for both engines on your machine. Marlin publishes no numbers until they come from documented
hardware.

## Settings

These apply to both engines:

| Key | Default | Meaning |
| --- | --- | --- |
| `marlin.server.engine` | highest priority on the classpath | `helidon` or `jdk` |
| `marlin.server.host` | `0.0.0.0` | Interface to listen on |
| `marlin.server.port` | `8080` | Port; `0` picks a free one |
| `marlin.server.max-body-size` | `10MB` | Largest request body; larger ones get 413 ([Files](files.md#request-body-size)) |
| `marlin.server.shutdown-grace` | `10s` | Time for requests in progress to finish on shutdown |
| `marlin.server.drain-delay` | `0s` | Time readiness reports DOWN before the server stops accepting requests |

Shutdown works the same way on both engines: see [health and shutdown](health-and-shutdown.md).
