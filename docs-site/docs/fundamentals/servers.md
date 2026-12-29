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
| [Server-sent events](../techniques/server-sent-events.md) | Yes | Yes |
| [gRPC](../microservices/grpc.md), and HTTP/2 for routes | No | Yes, with marlin-grpc |
| [WebSockets](../techniques/websockets.md) | No | Yes, with marlin-sockets |

Marlin builds the APIs for these features (`EventStream`, `@Socket`, `@GrpcService`), and each
engine serves the protocols it supports. If an app uses a feature its engine can't serve, it
doesn't start, and the error tells you to switch to `marlin-server-helidon`. See ADR 0013 in the
repository for the plan.

## Costs

Helidon brings its own jars; the JDK server brings none. `benchmarks/engines/run.sh` in the
repository measures startup, memory, throughput and latency for both engines on your machine.
Marlin publishes no numbers until they come from documented hardware.

## Settings

These apply to both engines:

| Key | Default | Meaning |
| --- | --- | --- |
| `marlin.server.engine` | highest priority on the classpath | `helidon` or `jdk` |
| `marlin.server.host` | `0.0.0.0` | Interface to listen on |
| `marlin.server.port` | `6275` | Port; `0` picks a free one. In the dev profile, a taken port of 6275-6299 moves to the next free one ([ports](#ports)) |
| `marlin.server.max-body-size` | `10MB` | Largest request body; larger ones get 413 ([Files](../techniques/files.md#request-body-size)) |
| `marlin.server.shutdown-grace` | `10s` | Time for requests in progress to finish on shutdown |
| `marlin.server.drain-delay` | `0s` | Time readiness reports DOWN before the server stops accepting requests |

Shutdown works the same way on both engines: see [health and shutdown](health-and-shutdown.md).

## Ports

Black Marlin apps listen on **6275** unless `marlin.server.port` says otherwise. It spells "MARL" on a phone keypad, and it's in a block IANA hasn't assigned (6270-6299), so it rarely meets another program the way 8080 does. Marlin uses 6275-6299:

- `marlin new` writes `port: 6275`, and `PORT` (default 6275) in the prod profile.
- In a [workspace](workspaces.md), each new app takes the next free port: 6276, 6277, and so on.
- In the dev profile, when another program holds the app's port and it's one of 6275-6299, the app takes the next free one and says so: `Port 6275 is taken, so this dev app listens on 6276.` `marlin dev` with several apps does the same for each.
- In every other profile the port never moves: if it's taken, startup fails and says to stop the other program or change `marlin.server.port`. Load balancers, health probes and containers expect a fixed port.

Apps created before 6275 became the default keep the port their `application.yml` sets. `marlin add docker` and `marlin add kubernetes` use the port of your prod profile.

## Limits

What a client may send, and how long it may take. Both engines apply them:

| Key | Default | Past it |
| --- | --- | --- |
| `marlin.server.max-request-line` | `8KB` | The method, path and query: 414 |
| `marlin.server.max-header-size` | `8KB` | All request headers together: 431 |
| `marlin.server.header-timeout` | `20s` | Time from the request line to the end of the headers: the connection is closed |
| `marlin.server.read-timeout` | `30s` | Longest pause while a request body arrives: 408, and the connection is closed; `0` waits forever |
| `marlin.server.idle-timeout` | `75s` | How long a connection waits for its next request, including the first: closed |
| `marlin.server.max-connections` | `8192` | Open connections; more wait until one closes |
| `marlin.server.max-body-size` | `10MB` | The request body: 413 |

The sizes are Tomcat's and Jetty's. The idle timeout is longer than the 60 seconds load balancers
such as AWS's keep an idle connection, so the server never closes one the balancer is about to
reuse; if yours keeps them longer, raise it above that. Apps that send large cookies or long tokens
may need a larger `max-header-size`.

Each refusal is logged with the setting that refused it, once and then at most once a minute with
a count, so a flood of bad requests can't flood the log:

```text
Refused a request: headers larger than 8KB. If real clients send this, raise
marlin.server.max-header-size.
```

Marlin also refuses, with 400, paths that could pass for another path: characters that should be
percent-encoded, malformed escapes, escapes that aren't UTF-8, an encoded NUL, slash (`%2F`) or
backslash (`%5C`), and `.` or `..` segments. A path is decoded once, so a path parameter never
holds a slash or `..` the client encoded twice.

`tests/engines` in the repository sends both engines malformed requests, smuggling attempts,
oversized lines and headers, these paths, and slow clients over raw sockets, and checks each is
refused and the server keeps answering ([ADR 0044](https://github.com/blackmarlin-dev/black-marlin/blob/main/docs/adr/0044-hardening-the-request-path.md)).

`tests/fuzz` fuzzes the parsers Marlin runs on request input (paths, `Range`, multipart, query
strings, cookies, media types, `X-Forwarded-For` and JSON bodies) with Jazzer, briefly on every
build and for longer every night.

Two limits depend on the engine:

- The JDK server reads `header-timeout`, `idle-timeout` and `max-connections` once per JVM, when its
  first server starts. A second app in the same JVM with other values runs with the first one's,
  and logs that it does.
- On Helidon, a port that serves HTTP and gRPC together waits for a new connection's first bytes
  before `idle-timeout` applies, so a connection that sends nothing stays open until
  `max-connections` is reached. Serve gRPC on a port of its own with `marlin.grpc.port` to close
  those too.

The JDK server is for tests and small tools. In the `prod` profile, an app on it logs a warning at
startup that names `marlin-server-helidon`; set `marlin.server.jdk-in-production: true` to silence
it for a tool that knowingly runs that way.

## Compression

Responses go out uncompressed unless you turn compression on. Turn it on when no proxy or CDN in
front of the app compresses already; otherwise both pay for the same work.

```yaml
marlin:
  server:
    compression:
      enabled: true
      min-size: 1KB     # smaller bodies go out as they are
      types:            # the types compressed
        - application/json
        - application/problem+json
        - text/html
        - text/plain
        - text/css
        - text/javascript
        - application/javascript
        - image/svg+xml
```

`min-size` and `types` show their defaults. A response is gzipped when the client's
`Accept-Encoding` allows gzip, its body is at least `min-size`, its type is listed, and the
gzipped body is smaller. Then it gets `Content-Encoding: gzip`, and a strong `ETag` becomes weak
(`W/"…"`), since the bytes differ. Every response that could be compressed gets
`Vary: Accept-Encoding`, so a cache keeps the two versions apart.

These always go out as they are:
- **Files and other streamed bodies** ([Files](../techniques/files.md)), including `Range` answers.
- **Responses that set a cookie.** A secret beside text the caller sent, compressed together,
  can be guessed from response sizes (the BREACH attack), and cookies are where secrets
  usually sit.
- **Routes marked `@NoCompression`**, on the method or the `@Controller`, for a page that holds a
  secret such as a CSRF token beside the caller's input. In a handler, `ctx.noCompression()` does
  the same for one response.

Both engines compress the same way, and `tests/engines` checks they do. Only gzip is offered:
the JDK has no Brotli or zstd.

`marlin doctor` warns when compression is on for `prod` and a proxy in the project's deployment
files compresses too: nginx's `gzip on`, a Caddyfile's `encode`, or Traefik's `compress`
middleware.

### Compressed request bodies

A request body with `Content-Encoding: gzip` is refused with 415 unless you allow it:

```yaml
marlin:
  server:
    compression:
      requests: true
```

Then the body is unpacked as it's read, and `max-body-size` counts the unpacked bytes, so a small
gzipped body can't expand past the limit (413). A body that says gzip but isn't answers 400. Other
codings, such as `br`, answer 415. This setting is separate from `enabled`: an app can accept
gzipped uploads without compressing its answers.

## ETags

Every JSON answer to a GET or HEAD gets an `ETag`, a hash of its body. A request that sends it
back in `If-None-Match` and would get the same body is answered `304 Not Modified`, with no
body. The [TypeScript client's cache](../apis/query-cache.md#unchanged-data) does this when it
refreshes data, so unchanged data costs a request but no download.

- Only `200` answers with a JSON type (`application/json` or `…+json`). Errors, files, streams
  and other types are sent as they are.
- A handler that sets its own `ETag` keeps it, and a matching `If-None-Match` still gets a 304.
- A compressed body's ETag is weak (`W/"…"`), and still matches the uncompressed one.
- When the answer is a [`@Cached`](../data/caching.md#etags-from-cached-results) result, the ETag is the
  cache entry's version, so a 304 is sent without writing the result as JSON.
- `marlin.http.etags: false` turns them off.

The server still runs the handler to answer a request with `If-None-Match`. The 304 saves the
download, and with `@Cached` the JSON too, not the handler's work.

## Testing

`TestApp` starts the app on a free port, on whichever engine is on the test classpath, so tests
don't need a port of their own. To run them on the JDK server while production uses Helidon,
set `marlin.server.engine: jdk` in `application-test.yml`, as above.

## Coming from Spring Boot

| Spring Boot | Black Marlin |
| --- | --- |
| Tomcat, Jetty or Undertow, chosen by dependency | Helidon or the JDK server, chosen by dependency |
| `server.port` | `marlin.server.port` (6275) |
| `server.max-http-request-header-size` | `marlin.server.max-header-size` |
| `spring.servlet.multipart.max-request-size` | `marlin.server.max-body-size` |
| `server.compression.enabled` | `marlin.server.compression.enabled` |
| `spring.threads.virtual.enabled: true` | Always on: one virtual thread per request |

## When it fails

| Problem | Error |
| --- | --- |
| The port is taken, outside the dev profile | `Cannot listen on 0.0.0.0:6275: another process is using it. Stop that process, or change marlin.server.port (MARLIN_SERVER_PORT).` |
| An engine that isn't on the classpath | `marlin.server.engine is 'jdk', but that engine isn't on the classpath. Available: helidon. Add dev.blackmarlin:marlin-server-jdk or change the setting.` |
| An engine name that isn't one | `marlin.server.engine is 'netty', which isn't an HTTP engine. Black Marlin's engines are helidon and jdk; on the classpath: helidon. Set it to one of those, or remove it to use helidon.` |

## Related pages

- [Health and shutdown](health-and-shutdown.md): probes, draining and the grace period
- [Files](../techniques/files.md): uploads, downloads and `Range` requests
- [Server-sent events](../techniques/server-sent-events.md) and [gRPC](../microservices/grpc.md)
- [Workspaces](workspaces.md): ports for several apps
