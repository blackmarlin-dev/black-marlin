---
title: Guards
---

# Guards

A guard has a single responsibility: it determines whether a given request will be handled by the route handler or not, depending on conditions present at runtime (permissions, roles, API keys, IP allowlists, feature flags).

```mermaid
flowchart LR
  Req["Incoming Request"] --> M["Middleware"]
  M --> G["Guard (canActivate)"]
  G -- "true" --> H["Interceptors & Handler"]
  G -- "false / throws" --> E["403 Forbidden / 401 Unauthorized"]
```

In Black Marlin, guards run **after** routing and global middleware, and **before** interceptors, parameter binding, and the route handler.

## Built-in access annotations (deny by default)

Black Marlin enforces **deny by default** on every route. Every route—or its `@Controller`—must declare who may call it, or the build fails:

```text
HelloController.java:18: error: GET /hello (HelloController.hello) doesn't say who may
  call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or
  @Permission(...) to the method or to HelloController, or @Authenticated to the root
  module to make signed-in callers the app's default.
```

| Annotation | Who may call |
| --- | --- |
| `@Public` | Anyone, signed in or not |
| `@Authenticated` | Any signed-in caller |
| `@Roles("ADMIN")` | Signed-in callers holding the role |
| `@Permission("orders:refund")` | Signed-in callers holding the permission |
| `@Permission(rule = OwnsOrder.class)` | Signed-in callers allowed by a request-aware `Rule<T>` |
| `@RoleGroup("ENGINEERING")` | Signed-in callers with one of the group's roles |
| `@PermissionGroup("EDITOR")` | Signed-in callers with all of the group's permissions |
| `@SecondFactor(within = "PT10M")` | Callers who confirmed MFA within the given duration |

For full details on JWT/session authenticators, role catalogs, stored groups, and `Rule<T>`, see [Security & access](../security/overview.md).

## Custom guards (`Guard` + `@UseGuards`)

For custom authorization logic (such as verifying a webhook signature, checking an internal API key, or enforcing a feature flag), implement `dev.blackmarlin.core.http.Guard`:

```java
package com.example.security;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.HttpStatusException;

@Injectable
public class ApiKeyGuard implements Guard {

    private final ApiKeysConfig config;

    public ApiKeyGuard(ApiKeysConfig config) {
        this.config = config;
    }

    @Override
    public boolean canActivate(Context ctx) {
        String key = ctx.header("X-Api-Key")
            .orElseThrow(() -> HttpStatusException.unauthorized("Missing X-Api-Key header"));
        return config.validKeys().contains(key);
    }
}
```

Apply the guard at the controller level or on individual route methods with `@UseGuards`:

```java
@Controller("/webhooks")
@Public
@UseGuards(ApiKeyGuard.class)
public class WebhooksController {

    @Post("/stripe")
    public void stripe(@Body StripeEvent event) { ... }
}
```

`marlin g gu` writes a guard that lets every request through, ready to fill in, and lists it in
the root module's `providers`:

```bash
marlin g gu api-key
```

```text
Created src/main/java/com/example/shelf/apikey/guard/ApiKeyGuard.java
Registered ApiKeyGuard in src/main/java/com/example/shelf/AppModule.java (providers)
```

### Return values and exceptions

- Returning `true` allows the request to proceed to interceptors and the route handler.
- Returning `false` automatically aborts the request with **`403 Forbidden`** (`Access denied by ApiKeyGuard`).
- Throwing `HttpStatusException.unauthorized(...)` aborts the request with **`401 Unauthorized`**.

### Dependency injection in guards

Because `@UseGuards` classes are resolved as providers, list your guard in the module's `providers` (or import a module that exports it) to inject services, repositories, or `@Config` records into its constructor. A guard with no dependencies only needs a public no-argument constructor.

## Testing

A test sends what the guard checks. This controller is guarded by an `ApiKeyGuard` that compares
the `X-Api-Key` header with the `reports.api-key` setting, and the test sets that key with
`properties`:

```java
package com.example.shelf.reports;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import org.junit.jupiter.api.Test;

@MarlinTest(value = ReportsModule.class, properties = "reports.api-key=test-key")
class ReportsControllerTest {

    @Test
    void theRightKeyGetsIn(TestClient client) {
        assertEquals(200, client.withHeader("X-Api-Key", "test-key").get("/reports/daily").status());
    }

    @Test
    void aWrongOrMissingKeyIsRefused(TestClient client) {
        assertEquals(403, client.withHeader("X-Api-Key", "guess").get("/reports/daily").status());
        assertEquals(403, client.get("/reports/daily").status());
    }
}
```

For routes with access rules, sign the test client in as a test user. No token is needed:

```java
client.as(TestUser.of("ada").roles("ADMIN")).delete("/orders/7");
```

`AccessContract.verify(app)` calls every protected route as a stranger and expects 401 or 403,
so a route added later is covered without a new test. `marlin new` writes it as `AccessTest`.
See [Testing](testing.md).

## Coming from Spring Boot or NestJS

| Spring Boot (Spring Security) | NestJS | Black Marlin |
| --- | --- | --- |
| `permitAll()` | No guard | `@Public` |
| `authenticated()` | `@UseGuards(AuthGuard('jwt'))` | `@Authenticated` |
| `@PreAuthorize("hasRole('ADMIN')")` | `@Roles('ADMIN')` with a `RolesGuard` you write | `@Roles("ADMIN")` |
| `@PreAuthorize("hasAuthority('orders:refund')")` | A permissions guard you write | `@Permission("orders:refund")` |
| An `AuthorizationManager` or `HandlerInterceptor.preHandle` | `CanActivate` with `@UseGuards` | `Guard` with `@UseGuards` |
| `@WithMockUser(roles = "ADMIN")` in tests | A fake guard or a signed test token | `client.as(TestUser.of("ada").roles("ADMIN"))` |

In both, a route is open until something protects it. Here, a route without an access rule
doesn't compile.

## When it fails

**A route has no access rule:**

```text
HelloController.java:18: error: GET /hello (HelloController.hello) doesn't say who may
  call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or
  @Permission(...) to the method or to HelloController, or @Authenticated to the root
  module to make signed-in callers the app's default.
```

**A class in `@UseGuards` doesn't implement `Guard`:**

```text
HelloController.java:14: error: Nope is used in @UseGuards but doesn't implement Guard.
  Add `implements Guard` to it.
```

**The guard isn't in the module's providers**, nor exported by a module it imports:

```text
HelloController.java:14: error: Guard KeyGuard isn't available in HelloModule. Add it to
  providers, or import a module that exports it.
```

## Related pages

- [Access rules](../security/access-rules.md): roles, permissions, groups and `Rule<T>`
- [Signing callers in](../security/sign-in.md): the JWT, session and API key authenticators
- [Middleware](middleware.md) and [interceptors](interceptors.md): the steps around guards
- [Request lifecycle](../fundamentals/request-lifecycle.md): where guards run
