---
title: API gateway
---

# API gateway

A gateway is one public address in front of several services. It checks who is calling, then
sends each request to the service that answers it. In Black Marlin a gateway is a Marlin app with
`marlin-gateway`: its routes are config, and any logic of your own is plain Java.

- Routes match a path and methods, and send the request to a URL or a service name.
- Every route says who may call it. A route that doesn't say stops the app at startup.
- Request and response bodies stream through, so uploads and downloads aren't held in memory.
- The app's own routes, `/health` and the Dev UI keep working beside the gateway's routes.

## Quick start

Create an app for the gateway with the module:

```bash
marlin new edge --features gateway
```

In an app you already have, `marlin add gateway` adds it.

Then list the routes in `application.yml`:

```yaml
marlin:
  gateway:
    routes:
      orders:
        path: /api/orders/**       # ** takes the rest of the path
        to: http://localhost:6276  # a URL, or a service name
        strip-prefix: 1            # /api/orders/7 goes upstream as /orders/7
        access: authenticated
      catalog:
        path: /api/catalog/**
        methods: [GET]
        to: catalog
        strip-prefix: 1
        access: public
```

Run it with `marlin dev`. A request to `/api/orders/7` is checked for a signed-in caller, then
sent to `http://localhost:6276/orders/7` with its query, headers and body. The answer comes back
as the service sent it.

## Routes

Each route under `marlin.gateway.routes.<name>` has these settings:

| Setting | Meaning | Default |
| --- | --- | --- |
| `path` | An exact path such as `/status`, `/api/orders/**` for everything under a path, and `{id}` or `*` for a segment with any value, as in `/books/{id}/reviews` | required |
| `methods` | The methods it takes, such as `[GET, POST]` | every method |
| `to` | A URL, or a service name looked up as [service discovery](service-discovery.md) does | required |
| `strip-prefix` | How many leading path segments to drop before sending | `0` |
| `access` | `public`, `authenticated`, `roles` or `permissions`; see below | required |
| `timeout` | How long the service has to start answering, and the longest pause in a streamed answer | `30s` |
| `forward-authorization` | Whether the caller's `Authorization` header goes to the service | `true` |

The most specific route wins. Where two paths first differ, fixed text beats `{id}` or `*`, so
`/books/mine` wins over `/books/{id}`. Then a longer path beats a shorter one, and an exact path
beats `/**`. Two routes with the same path and methods stop the app, since one would never be
used.

A gateway route takes its paths before the app's own routes. `/health` and `/_marlin` always stay
with the app.

When `to` has a path, the request's path goes after it: with `to: http://billing:6275/v2`, a
request for `/invoices` goes to `http://billing:6275/v2/invoices`.

### Service names

A `to` that isn't a URL is a service name, found the way an HTTP client finds one: a list under
`marlin.discovery.services`, a discovery module such as marlin-consul, or the Kubernetes Service
of that name.

```yaml
marlin:
  discovery:
    services:
      catalog: [http://10.0.0.5:6275, http://10.0.0.6:6275]
```

Requests are spread over the instances in turn. When an instance refuses the connection, the
request goes to the next one, up to three in all. Nothing reached the service, so this is safe
for a POST too. The instance that refused is left out for `marlin.discovery.eject-for` (30
seconds by default).

## Routes from your apps

In a [workspace](../fundamentals/workspaces.md), the CLI can write the routes for you from the apps'
controllers. It reads each app's paths, methods and access, so the gateway checks what the app
checks:

```bash
marlin g app edge --features gateway,security --routes-to all
```

For a gateway you already have, run `marlin add gateway --routes-to all` in its folder.
`--routes-to orders,catalog` takes only those apps. With a catalog app that has public reads and
an editor-only `POST /books`, and an orders app whose routes all need a signed-in caller, it
prints:

```
Added 6 gateway routes to src/main/resources/application.yml:
  catalog-books-get         /books (GET) -> catalog, public
  catalog-books-post        /books (POST) -> catalog, role EDITOR
  catalog-books-id-get      /books/{id} (GET) -> catalog, public
  catalog-books-id-delete   /books/{id} (DELETE) -> catalog, signed in
  catalog-books-id-reviews  /books/{id}/reviews (GET) -> catalog, public
  orders                    /orders/** -> orders, signed in
```

The routes are plain config, and you can change them like any other:

```yaml
# marlin:gateway-routes:start
routes:
  # from catalog: POST /books, role EDITOR
  catalog-books-post:
    path: /books
    methods: [POST]
    to: catalog
    access:
      roles: [EDITOR]
  # from orders: GET /orders, signed in
  orders:
    path: /orders/**
    to: orders
    access: authenticated
# marlin:gateway-routes:end
```

- Where every path under a prefix belongs to one app with one kind of access, that's one `/**`
  route. Elsewhere there is a route for each path, with its methods.
- `to` is the app's service name, and paths go to the app as they are. `marlin dev` at the
  workspace's root tells the gateway where each app runs.
- Access the gateway can't check, such as `@Roles(match = ALL)` or a rule class, becomes
  `authenticated`, and the comment says what the app still checks.
- A path and method that two apps both have, such as the `GET /hello` each new app starts with,
  is left out and listed, since the gateway can't tell which app a call is for.
- `/health` and `/_marlin` are left out, and so are other gateways, unless you name them.

Run it again after the apps change. It adds what's new and leaves your routes as they are. It
lists the routes the apps now describe differently, and the ones they no longer describe, for you
to change or remove.

A gateway keeps no data of its own, since every call passes through it and any instance should be
able to take any call. So `marlin add` refuses postgres, mongo and accounts in a gateway, and a
gateway in an app that has them. Put the data in the app that owns it, such as
`marlin g app identity --features postgres,security,accounts`, and send its paths there.

## Access

Routes are closed until they say who may call them, as controllers are:

```yaml
access: public                          # anyone
access: authenticated                   # any signed-in caller
access: { roles: [admin, support] }     # signed in, with one of these roles
access: { permissions: [orders:read] }  # signed in, with one of these permissions
```

The gateway checks callers with the app's authenticators, so the
[authentication](../security/sign-in.md) settings apply. For a gateway that accepts your identity provider's access tokens:

```bash
marlin add security
```

```yaml
auth:
  issuer-uri: https://id.acme.dev/realms/shop
  audience: shop-api
  roles-claim: realm_access.roles
```

A refused request is answered 401 or 403 at the gateway and never reaches the service. The
service still checks its own routes: the gateway isn't the only line of defence.

The caller's `Authorization` header goes to the service with the request, so the service sees
the same token. Set `forward-authorization: false` for a service that shouldn't get it.

## What the service receives

The service gets the request as the client sent it, with these changes:

- the path, after `strip-prefix`, still percent-encoded as sent, and the query unchanged;
- `X-Forwarded-For`, `X-Forwarded-Proto` and `X-Forwarded-Host`, saying who called and how;
- `X-Request-Id`, the same id the gateway logs and returns, so one request can be followed
  through both apps' logs;
- no hop-by-hop headers (`Connection`, `Keep-Alive`, `TE`, `Upgrade`, `Proxy-Authorization` and
  the headers `Connection` names).

A client's own `X-Forwarded-*` headers are kept only when it is a proxy listed in
`marlin.server.trusted-proxies`. Otherwise anyone could claim any address.

The service's answer comes back with its status, headers and body. Every `Set-Cookie` line is
passed on unchanged.

Paths that Marlin refuses for every app, such as one with a `..` segment or an encoded slash, are
answered 400 by the gateway. They never reach a service that might read them another way.

### Bodies

Bodies stream both ways. A request body may be up to `marlin.gateway.max-body-size` (100MB by
default), which is separate from the 10MB limit on the app's own routes:

```yaml
marlin:
  gateway:
    max-body-size: 1GB
```

### Connections

The gateway talks HTTP/1.1 to services and keeps connections open between requests, up to
`marlin.gateway.max-idle-connections` (256) idle ones per instance. A connection idle for longer
than `marlin.gateway.idle-timeout` (4 seconds) is closed instead of reused, since services close
idle connections too: Node.js does after 5 seconds.

If a service closed a connection just as the gateway reused it, a GET, HEAD or OPTIONS request
is sent again on a new connection, and so is one with an `Idempotency-Key` header. Other requests
aren't, since the service may have acted on them; the caller gets a 502.

## Filters

A filter is Java that runs on gateway routes before the request goes upstream. It can add or
remove headers, change the path, or answer without calling the service. Write it as a class that
implements `GatewayFilter` and register it as a provider of a module:

```java
package com.example.edge;

import dev.blackmarlin.gateway.GatewayExchange;
import dev.blackmarlin.gateway.GatewayFilter;
import java.util.Set;

public final class TenantHeader implements GatewayFilter {

    @Override
    public void handle(GatewayExchange exchange, Next next) throws Exception {
        String host = exchange.context().header("Host").orElse("");
        exchange.header("X-Tenant", host.split("\\.")[0]);
        next.run();
    }

    @Override
    public Set<String> routes() {
        return Set.of("orders");   // empty, the default, for every route
    }
}
```

```java
@Module(providers = TenantHeader.class)
public final class AppModule {
}
```

To answer at the gateway, set the response on `exchange.context()` and return without calling
`next.run()`. Filters run in `order()`, lowest first, after the route's access check.

## Testing

Start the gateway with `TestApp` and point a route at a stub service:

```java
class GatewayTest {

    private final StubServer orders = StubServer.start();

    @AfterEach
    void stop() {
        orders.close();
    }

    @Test
    void ordersGoUpstream() {
        orders.on("GET", "/orders/7").reply(200, Map.of("id", 7));
        try (TestApp app = TestApp.builder(AppModule.class)
            .property("marlin.gateway.routes.orders.to", orders.url())
            .start()) {
            TestClient ann = app.client().as(TestUser.of("ann"));
            assertEquals(200, ann.get("/api/orders/7").status());
            assertEquals(401, app.client().get("/api/orders/7").status());
        }
    }
}
```

## Coming from Spring Cloud Gateway or NestJS

| Spring Cloud Gateway | Black Marlin |
| --- | --- |
| `spring.cloud.gateway.routes[].predicates: Path=/api/orders/**` | `marlin.gateway.routes.orders.path: /api/orders/**` |
| `uri: lb://orders` | `to: orders` |
| `filters: StripPrefix=1` | `strip-prefix: 1` |
| A `GlobalFilter` or `GatewayFilterFactory` on WebFlux | `GatewayFilter`, plain blocking Java on virtual threads |
| Routes are open unless Spring Security closes them | Each route must say `access` |

NestJS has no gateway of its own; teams put Express middleware such as `http-proxy-middleware` in
front, or run NGINX. In Marlin the gateway is an app like the others, with the same config, tests
and Dev UI.

## When it fails

A route without `access` stops the app at startup:

```
Gateway route billing doesn't say who may call it, and routes are closed until
  they do. Add marlin.gateway.routes.billing.access: public, authenticated, or
  roles or permissions, such as `access: { roles: [admin] }`.
```

A service that isn't running is answered 502. The caller is told only `The gateway couldn't
reach billing.`, since where services run is nobody else's business. The gateway's log names the
address it tried and the setting:

```
The gateway couldn't reach billing at http://127.0.0.1:6276: nothing accepted
  the connection. Check that it's running and that
  marlin.gateway.routes.billing.to points at it.
```

The gateway tries up to three instances before answering 502, and leaves each one that refused
out for `marlin.discovery.eject-for`.

A service that doesn't start answering within the route's `timeout` is answered 504, and the log
names the timeout setting. A body over `marlin.gateway.max-body-size` is answered 413.

A path segment that mixes text with a wildcard, such as `/books/id{id}`, stops the app:

```
marlin.gateway.routes.x.path is /books/id{id}, and its segment id{id} mixes
  text with a wildcard. A segment is text, {name} or * for any one value, and
  /** at the end takes the rest.
```

`marlin add gateway --routes-to` names an app the workspace doesn't have:

```
the workspace has no app billing. Its apps are catalog, orders; use
  --routes-to all for every one.
```

An answer that isn't valid HTTP/1.1 is answered 502, and nothing of it reaches the caller. That
includes an answer with both `Content-Length` and `Transfer-Encoding`, whose end a gateway and a
service could read differently. The log says what was wrong with it.

## Related pages

- [Service discovery](service-discovery.md): how service names are found.
- [Authentication](../security/sign-in.md): the JWT and API-key authenticators the gateway uses.
- [Authorization](../security/access-rules.md): roles and permissions.
- [HTTP client](../techniques/http-client.md): calling one service from another without the
  gateway.
