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
error: GET /orders/export (OrdersController.export) doesn't say who may call it, and routes are
  denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method
  or to OrdersController.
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

### Return values and exceptions

- Returning `true` allows the request to proceed to interceptors and the route handler.
- Returning `false` automatically aborts the request with **`403 Forbidden`** (`Access denied by ApiKeyGuard`).
- Throwing `HttpStatusException.unauthorized(...)` aborts the request with **`401 Unauthorized`**.

### Dependency injection in guards

Because `@UseGuards` classes are resolved as providers, list your guard in the module's `providers` (or import a module that exports it) to inject services, repositories, or `@Config` records into its constructor. A guard with no dependencies only needs a public no-argument constructor.
