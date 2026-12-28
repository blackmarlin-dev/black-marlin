# 0066. marlin-gateway: the workspace's front door, configured like the apps behind it

**Status:** In progress: phase 1 of 4 built · **Date:** 2026-12-25 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0015](0015-security-deny-by-default.md), [0024](0024-typed-config-live-values-and-secrets.md), [0044](0044-hardening-the-request-path.md), [0046](0046-performance-programme.md), [0056](0056-workspaces-and-libraries.md) · **With:** [0065](0065-oauth-roles-working-together.md)

## Context
Teams with several services put one gateway in front of them for routing, authentication,
rate limits, retries and a single public address. The common choices:
- **Spring Cloud Gateway:** route predicates and filters in YAML or a Java DSL, on reactive
  WebFlux (or, newer, Spring MVC). Custom filters in the reactive model are hard to write and
  hard to debug.
- **Kong, Envoy, Traefik and NGINX:** fast, but configured in their own languages, with plugins
  in Lua, C++ or Go. None of them knows the apps behind it: their routes, access rules or
  service names.

A Marlin workspace already knows a lot about its apps: each app's routes and the access rule on
every route (`marlin-metadata.json`), service names (ADR 0032), ports (ADR 0062) and the
compose file (ADR 0017). A gateway that reads that knowledge needs little configuration, and it
can refuse a request at the edge with the same rule the app would apply. Marlin also has most of
the parts a gateway needs:
- the Helidon engine on virtual threads;
- the hostile-input limits (ADR 0044);
- JWT and API-key authentication (ADR 0015) and rate limits on Redis (ADR 0016);
- live config (ADR 0024), service discovery through Consul, and the guarded benchmark tooling
  (ADR 0046).

The goal is a gateway that is simpler to set up than Spring Cloud Gateway, secure by default,
and fast. "Fast" is a measured statement only: nothing is claimed until `benchmarks/gateway` has
committed results.

## Decision

### GW1. A gateway is a Marlin app
- `marlin g app edge --gateway` in a workspace, or `marlin new edge --gateway`, writes an app with
  marlin-gateway. Its routes are config; its filters are Java.
- It runs on the Helidon engine. Filters are plain blocking code on virtual threads, debugged
  like any route, not a reactive pipeline.

```yaml
marlin:
  gateway:
    routes:
      orders:
        path: /api/orders/**
        to: orders                  # a workspace app, a service name or a URL
        strip-prefix: 1
        access: authenticated       # public | authenticated | roles: [...] | permissions: [...]
        timeout: 5s
        retry: { attempts: 2, on: [502, 503, 504] }
        rate-limit: 100/min per caller
```

- **Deny by default reaches the edge:** a route without `access` fails startup with the fix, as an
  unannotated controller fails the build (ADR 0015).

### GW2. Routes from the apps
- With `routes: from-workspace`, the CLI writes the gateway's routes from each app's metadata:
  paths, methods and access rules. The gateway refuses at the edge what the app would refuse, and
  the app still checks, since the gateway is never the only line of defence.
- `marlin routes --project edge` shows the merged table: path, target app, access, limits.
- `marlin security diff` covers the gateway's routes, so a change that opens a route fails CI.

### GW3. Proxying
- Bodies stream both ways without buffering; the request size limit (ADR 0044) still applies.
- Hop-by-hop headers are dropped. `Forwarded` and `X-Forwarded-*` are set; incoming ones are
  trusted only from configured proxies, as in the apps. The request ID and W3C `traceparent` are
  passed on.
- Upstream connections are pooled, over HTTP/1.1 or HTTP/2.
- Load balancing spreads requests across an app's instances, by least in flight or round robin.
  Instances come from compose service names, DNS, Consul, or Kubernetes later. An instance whose
  `/health/ready` fails is taken out of rotation.
- **Retries only when safe:** GET, HEAD and OPTIONS, or a request with an `Idempotency-Key`, and
  only on connection failures or the listed statuses, with a retry budget so retries can't pile up
  during an outage.
- A circuit breaker per upstream opens after repeated failures and answers 503 with `Retry-After`,
  instead of letting requests queue behind a failing service.

### GW4. Security at the edge
- Authentication: JWT with the issuer's keys and audience checks, API keys, mTLS from clients.
- Calls upstream either forward the caller's token or exchange it for one with the upstream's
  audience (ADR 0065, I4).
- **Backend-for-frontend:** for a browser app, the gateway is the OAuth client. The browser gets a
  session cookie with CSRF protection; tokens stay on the server and are refreshed there
  (ADR 0065, I5).
- CORS, security headers and the hostile-input suite apply as in every Marlin app. The gateway
  joins the suite in `tests/engines`.

### GW5. Traffic
- Rate limits and quotas per caller, API key, IP or route, on Redis across gateway instances.
- Header and path rewrites, and redirects.
- Weighted routes for canary releases; feature flag routing with marlin-flags; mirroring a share
  of traffic to a new version, with the mirror's responses discarded.

### GW6. Protocols
- Server-sent events pass through unbuffered, with heartbeats untouched.
- WebSocket upgrades are proxied once Marlin has WebSockets (a later ADR).
- gRPC is proxied over HTTP/2.

### GW7. Filters in Java
- `GatewayFilter` is an interface: `handle(GatewayExchange exchange, Next next)`. Filters are
  providers registered through the generated wiring (no scanning), ordered, and attached to all
  routes or to named routes.
- Common filters are built in, so most gateways need no Java at all.

### GW8. Seeing and running it
- Metrics per route and upstream: requests, latency, status classes, retries, open circuits.
  Plus access logs, and a Gateway section in the Dev UI (after launch, decided 2026-12-29):
  - routes with their path, methods, target and access, the app each was written from, and the
    paths left out because two apps share them;
  - a route tester: a path and method in, the route that wins and why out;
  - an access tester: a test user's roles or permissions, and whether the gateway lets the call
    through and which rule decides;
  - upstream instances: address, ejected or not and until when, idle connections;
  - live requests: route, instance, status, latency, and whether another instance was tried;
  - a rejected route change, with the error, while the running routes stay.
- Routes reload live (ADR 0024): a bad change is refused as a whole and the running routes stay.
- Graceful drain like the apps (ADR 0011). The generated compose file and Kubernetes manifests
  expose only the gateway; the apps stay private.

### GW9. Measured, not claimed
- `benchmarks/gateway` measures what the gateway adds over calling the app directly: latency at
  p50, p99 and p99.9, requests per second, CPU per request, and memory. It does this for plain
  proxying, with JWT checks, and with rate limits, and compares the same routes on Spring Cloud
  Gateway and Envoy.
- The suite uses the guard of ADR 0046 (quiet machine, cool-down before each gateway).
- JMH covers the filter chain and route matching. The allocation-per-request test covers proxying.
- No performance statement about the gateway appears anywhere until those results are committed.

## Phases
1. GW1, GW3 (streaming, pooling, timeouts) and GW4's JWT and API keys, with `benchmarks/gateway`
   from the first commit.
2. GW2 (routes from the workspace), load balancing and health, rate limits, retries and the
   circuit breaker.
3. The backend-for-frontend and token exchange, together with ADR 0065.
4. GW6 (SSE, then gRPC, then WebSockets), GW5 (canary, flags, mirroring) and the Dev UI section.

Phase 1 was built before launch (2026-12-28), with GW2 and the retry of refused connections from
phase 2. The rest of phase 2 comes after launch (decided 2026-12-29): retrying a request whose
connection was refused is the one traffic feature before it. After launch: ejecting instances
that time out (by consecutive failures, with a cap on how many are out at once), least-in-flight
picking, active health checks, the circuit breaker and retry budget, and in phase 4 weights,
canary and mirroring.

## Not doing
- **A scripting language or plugin runtime** (Lua, WASM). Filters are Java, built and tested like
  the rest of the app.
- **A service mesh.** No sidecars, and no traffic between services through the gateway: services
  call each other directly with marlin-client.
- **A control plane or admin UI first.** Config in the repository and live reload come first.
- **An API marketplace or developer portal.** The OpenAPI documents it would show already exist
  per app; a portal can follow.

## Consequences
- In a workspace, the gateway's routes and access rules come from the apps, so it can't silently
  drift from them, and CI catches a change that opens a route.
- Teams write gateway logic in the same Java as their services, on the same engine, with the same
  tests and Dev UI.
- It is one more production component to harden. It joins the hostile-input suite, the fuzz
  targets and the benchmarks before its first release.

## Phase 1 as built (2026-12-28)
- **Module:** `framework/marlin-gateway`. `GatewayFeature` installs through the Feature SPI and
  adds one global middleware. Routes come from `marlin.gateway.routes.<name>` with `path`
  (`/x/**` or exact), `methods`, `to` (a URL, or a service name through marlin-client's
  `Instances`), `strip-prefix`, `access`, `timeout` (30s) and `forward-authorization` (true).
  They are sorted most specific first. Two routes with the same path and methods stop the app.
- **Deny by default:** a route without `access` stops the app, and the error names the setting.
  `access` is `public`, `authenticated`, `{ roles: [...] }` or `{ permissions: [...] }`. It is
  checked with `app.access(rule)`, so JWT and API keys work as they do for routes, through
  marlin-security's authenticators (GW4's JWT and API keys).
- **Proxying:** over HTTP/1.1, with redirects not followed and `marlin.gateway.connect-timeout`
  (5s). The client is the gateway's own (`UpstreamClient`, below); it was first the JDK
  `HttpClient`.
  - Both bodies stream: the request body is read through `ctx.bodyStream` up to
    `marlin.gateway.max-body-size` (100MB), and the response goes back through
    `Download.stream`.
  - Hop-by-hop headers, and the headers `Connection` names, are dropped both ways.
  - `X-Forwarded-For`, `-Proto` and `-Host` and `X-Request-Id` are set. A client's own
    forwarding headers are kept only from a trusted proxy.
  - Every upstream `Set-Cookie` line is passed on unchanged. Other repeated headers are folded
    into one.
  - The path goes upstream still percent-encoded, after `strip-prefix`.
- **Errors:** an unreachable upstream is a 502, and the instance is ejected for
  `marlin.discovery.eject-for`. A timeout is a 504. Callers aren't told upstream addresses: the
  log has the address and the fix. A body over the limit is a 413.
- **Core additions:** `Exchange.headerNames()` (in both engines) and, on `Context`,
  `headers(name)`, `headerNames()`, `rawPath()`, `rawQuery()` and `setCookieHeader(line)`.
  `rawPath()` throws the same 400 routing would for a refused path (`..`, an encoded slash).
  Global middleware runs before routing, so without that check a gateway could pass such a path
  to a service that reads it another way. The engine contract tests cover the additions on
  Helidon and JDK.
- **Filters (GW7, early):** `GatewayFilter` with `handle(exchange, next)`, `routes()` and
  `order()`. Filters are found among the app's providers on a route's first request, with no
  scanning. `GatewayExchange` changes the headers and path sent upstream, or answers itself.
- **CLI:** `marlin add gateway`, or `marlin new edge --features gateway`, rather than a
  `--gateway` flag. Libraries refuse it. `/health` and `/_marlin` always stay with the app.
- **Benchmark (GW9, start):** `benchmarks/gateway/run.sh` calls the engines app directly, then
  through a gateway on the same machine: plain text, JSON, a POST and a 10 ms wait, with the
  guard. `--smoke` checks that every answer is the same both ways, and CI runs it. Spring Cloud
  Gateway, Envoy, JWT and rate-limit runs come later. No performance statement until results
  are committed.
- **Gateway's own client (2026-12-29):** a profile of the gateway under load (ADR 0088's suite)
  showed most of its CPU going to the JDK `HttpClient` handing each request to its selector
  thread and back, not to proxying. Helidon's WebClient blocks on the caller's thread, but it
  keeps the query in a map, so parameters change order, and with `skipUriEncoding` it writes the
  decoded query, so `%20` ends the request line. A gateway has to pass the request target on as
  sent, so Marlin's own client was written instead. It is `dev.blackmarlin.client.Http1` in
  marlin-client, which also sends `Http`'s `http://` calls (ADR 0018):
  - It blocks on the caller's virtual thread and writes the request target and headers as given.
    A path or header a filter set that could split the request (a space, CR or LF) is refused.
  - Connections are pooled per instance, newest first: `marlin.gateway.max-idle-connections`
    (256) idle ones, closed after `marlin.gateway.idle-timeout` (4s, under Node.js's 5s).
    A connection with bytes left after an answer isn't reused.
  - A reused connection that fails before any answer is retried once on a new connection, only
    for a GET, HEAD or OPTIONS request without a body or one with an `Idempotency-Key` (GW3).
    Phase 2's retries on statuses and the retry budget are still to come.
  - Answers are read strictly (RFC 9112): CRLF line ends, no folded headers, no control
    characters, one `Content-Length`, and never both it and `Transfer-Encoding`. Interim 1xx
    answers are skipped; 101 is refused until WebSockets (GW6). An answer that breaks a rule is a
    502, logged with the rule.
  - The route's `timeout` now also bounds each pause while the answer streams, as NGINX's
    `proxy_read_timeout` does. Before, it covered only the wait for the headers.
  - `Http1Test` covers it against an upstream that answers with exact bytes, and `tests/fuzz`
    gains `Http1ResponsesFuzzTest.responses`, in CI and the nightly run.
- **Left for later phases:** HTTP/2 upstreams, `Forwarded` and `traceparent`, load balancing by
  least in flight, health-based rotation, retries, the circuit breaker, live route reload,
  metrics per route, and joining the hostile-input suite in `tests/engines`. Routes from the
  workspace came next; see below.

## Phase 2, part 1 as built: routes from the workspace (2026-12-29)

GW2 is built in the CLI, as editable config rather than the `routes: from-workspace` setting
the decision sketched. A route the gateway reads at startup from other apps' builds would change
when they do, without review; written routes show up in a diff and can be changed by hand.

- `marlin g app edge --features gateway --routes-to all|a,b`, or `marlin add gateway
  --routes-to ...` for a gateway that exists, reads the chosen apps' `marlin-metadata.json`
  (compiling an app whose metadata is missing or stale) and writes their routes into the
  gateway's `application.yml`, between `# marlin:gateway-routes:start` and `:end`.
- The apps' endpoints go into one tree of path segments. A subtree with one app and one access
  becomes one `/**` route; elsewhere there is a route for each path and access, with its methods.
  `to` is the app's service name, and paths aren't rewritten.
- Access is what the gateway can check: `@Public`, `@Authenticated`, `@Roles` matching any one,
  `@Permission` matching any one. Anything else (`match = ALL`, a rule class) becomes
  `authenticated`, with a comment naming what the app still checks.
- A path and method two apps share is left out and listed; so are `/health`, `/_marlin` and,
  under `all`, other gateways.
- Running it again adds what's new and never changes a route already there. It lists routes the
  apps now describe differently, and routes with a `# from <app>` comment it no longer writes.
- To take the apps' paths as they are, gateway paths gained segments with any value: `{name}` or
  `*`, as in `/books/{id}/reviews`. At the first segment where two paths differ, fixed text wins.
- A gateway keeps no data of its own: `marlin add`, `marlin new` and `marlin g app` refuse
  postgres, mongo and accounts with a gateway, before writing anything, and name the two apps to
  make instead.
- A refused connection sends the request to the next instance not yet tried, up to three
  (`CONNECT_TRIES`), whatever its method: `Http1` throws `ConnectFailed` only before any byte is
  sent. Each instance that refused is ejected for `marlin.discovery.eject-for`, and the 502's
  log names every address tried.
- **After launch:** `marlin routes --project edge`, the gateway's routes in `marlin security
  diff`, rate limits, and the traffic work listed under Phases.
