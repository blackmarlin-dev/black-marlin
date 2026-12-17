---
title: Security and access
---

# Security and access

Routes are **denied by default**. Every route, or its controller, says who may call it, and the
build fails for a route that says nothing:

```
error: GET /orders/export (OrdersController.export) doesn't say who may call it, and routes are
  denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method
  or to OrdersController.
```

## Saying who may call a route

| Annotation | Who may call |
| --- | --- |
| `@Public` | Anyone, signed in or not |
| `@Authenticated` | Any signed-in caller |
| `@Roles("ADMIN")` | Signed-in callers with the role |
| `@Permission("orders:refund")` | Signed-in callers with the permission |

```java
import static dev.blackmarlin.annotations.Match.ALL;

@Controller("/orders")
@Authenticated                                    // every route below, unless it says otherwise
public class OrdersController {

    @Get
    @Public                                       // replaces the controller's rule
    public List<Order> list() { ... }

    @Get("/{id}")
    public Order get(@Param UUID id, @CurrentUser Principal caller) { ... }

    @Delete("/{id}")
    @Roles({"ADMIN", "SUPPORT"})                  // ADMIN or SUPPORT
    public void delete(@Param UUID id) { ... }

    @Post("/{id}/refund")
    @Permission(value = {"orders:read", "orders:refund"}, match = ALL)   // both
    public void refund(@Param UUID id) { ... }
}
```

- **A list means any of its names.** Add `match = ALL` to require every one.
- **`@Roles` and `@Permission` on one route** are both required.
- **A route's own annotation replaces its controller's**, so you can open one route inside an
  `@Authenticated` controller with `@Public`.
- Ask for the exact permission a route needs, such as `orders:refund`, rather than a broad role.

Callers who aren't signed in get **401** with a `WWW-Authenticate` header and a message saying how
to sign in. Signed-in callers without the role or permission get **403**: "This route needs roles
ADMIN or SUPPORT." Both are [problem details](requests.md).

The build also catches mistakes such as `@Public` together with `@Roles`, an empty list like
`@Roles({})`, a name with stray spaces, and `@CurrentUser` on a `@Public` route, where it would
always be 401.

## Seeing who may call what

`marlin routes` shows every route's access:

```
METHOD  PATH                 ACCESS                                     HANDLER
GET     /orders              PUBLIC                                     OrdersController.list
GET     /orders/{id}         signed in                                  OrdersController.get
DELETE  /orders/{id}         roles ADMIN or SUPPORT                     OrdersController.delete
POST    /orders/{id}/refund  permissions orders:read and orders:refund  OrdersController.refund
```

The same summary is in `marlin-metadata.json` and in `/openapi.json`, where protected operations
list their security scheme and their 401 and 403 responses.

## Signing callers in

An `Authenticator` provider recognises callers. `marlin add security` adds `marlin-security`, the
`auth.jwt-secret` setting, and an `auth/AuthModule` that provides a `JwtAuthenticator`:

```java
@Provides
static JwtAuthenticator jwt(Config config) {
    return JwtAuthenticator.builder()
        .secret(config.require("auth.jwt-secret"))
        .issuer("https://id.acme.dev")      // optional: only tokens from your identity provider
        .audience("orders-api")             // optional: only tokens meant for this API
        .build();
}
```

It reads `Authorization: Bearer <jwt>` (HS256) and rejects, with the reason, tokens that are
badly signed, expired, not yet valid (`nbf`), from another issuer, for another audience, or
without `sub`. Tokens must have `exp`; `allowTokensWithoutExpiry()` turns that off for tokens
you can revoke another way.

Roles come from the `roles` claim and permissions from `permissions`, each a JSON list or a
space-separated string. Change them with `rolesClaim(...)` and `permissionsClaim(...)`, for
example `permissionsClaim("scope")` for OAuth scopes.

RS256 and ES256 tokens, JWKS and OIDC providers are next (ADR 0015, phase S4).

### Your own authenticator

Implement `Authenticator` and add it to a module's providers. Return empty when the request has
no credential of your kind, so other authenticators can try; throw a 401 when it has one that's
wrong:

```java
@Injectable
public class ApiKeyAuthenticator implements Authenticator {

    @Override
    public Optional<Principal> authenticate(Context ctx) {
        Optional<String> key = ctx.header("X-Api-Key");
        if (key.isEmpty()) {
            return Optional.empty();
        }
        if (!keys.isValid(key.get())) {
            throw HttpStatusException.unauthorized("Invalid X-Api-Key.");
        }
        return Optional.of(Principal.of("billing-service", "SERVICE"));
    }

    @Override
    public String hint() {
        return "send an X-Api-Key header";   // shown in 401 messages
    }
}
```

With several authenticators, the first that recognises the caller wins. If an app has protected
routes but no authenticator, it doesn't start, and the error says which route needs one.

## The caller in a handler

`@CurrentUser Principal caller` gives the signed-in caller: `subject()`, `roles()`,
`permissions()` and `claims()`. The route's access check runs first, so it's never `null`.
Outside parameters, `Principal.current(ctx)` returns it.

## In tests

Tests don't need real tokens. In a `@MarlinTest`, sign in a test user for one test or a whole
class:

```java
@Test
@WithUser(subject = "ada", roles = "ADMIN")
void adminsCanDelete(TestClient client) {
    assertEquals(204, client.delete("/orders/7").status());
}

@Test
void othersCant(TestClient client) {
    var response = client.as(TestUser.of("bob").roles("USER")).delete("/orders/7");
    assertEquals(403, response.status());
}
```

Only apps started by `TestApp` accept test users, and only from their own client. Generated
controller tests use `@WithUser` once the app has security.
