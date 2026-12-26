---
title: Request lifecycle
---

# Request lifecycle

An incoming HTTP request flows through Black Marlin's `HttpPipeline` in a deterministic, well-defined order. Understanding this lifecycle helps you decide where to place cross-cutting logic—whether in middleware, guards, interceptors, or an error handler.

```mermaid
flowchart TD
  Req["1. Incoming HTTP Request"] --> Ctx["2. Context & ScopedValue binding"]
  Ctx --> GM["3. Global Middleware (app.use)"]
  GM --> R["4. Router Match (404 / 405 if unmatched)"]
  R --> RM["5. Route Middleware & Guards (@UseGuards)"]
  RM --> RL["6. @RateLimit Interceptor"]
  RL --> ID["7. @Idempotent Interceptor"]
  ID --> GI["8. Global Interceptors (app.useInterceptor)"]
  GI --> CI["9. Controller & Method Interceptors (@UseInterceptors)"]
  CI --> Bind["10. Parameter Binding & Compile-Time Validation"]
  Bind --> Auth["11. Access Check (@Authenticated, @Roles, @Permission, Rule)"]
  Auth --> Handler["12. Controller Method Execution (+ Promise/Future await)"]
  Handler --> After["13. Interceptors Return / Transform Body"]
  After --> Obs["14. RequestLog & Dev UI Observers"]
  Obs --> Commit["15. Commit HTTP Response & Cleanup"]

  GM -. "exception" .-> Err["ErrorHandler -> RFC 9457 Problem Details"]
  RM -. "exception / false" .-> Err
  RL -. "429" .-> Err
  Bind -. "400 / 415" .-> Err
  Auth -. "401 / 403" .-> Err
  Handler -. "exception" .-> Err
  Err --> Obs
```

## Step-by-step execution

### 1. Context & `ScopedValue` binding
Each request is dispatched on its own **virtual thread**. `HttpPipeline` creates a `DefaultContext` (wrapping the Helidon or JDK `Exchange`, `Config`, and `TrustedProxies`) and binds it to `RequestScope.CURRENT` using Java's `ScopedValue`, along with the request's `QueryLog` for SQL observability.

Because `ScopedValue` is used, `Context.current()` works anywhere on the request thread—and is automatically propagated into `async(...)` tasks.

### 2. Global middleware
Middleware registered via `app.use(...)` or `app.use("/prefix", ...)` runs in registration order **before** routing.
- `Middlewares.requestLogger()` records the start timestamp so it times the entire request, including routing and error handling.
- `Middlewares.cors()` handles `OPTIONS` preflight requests and adds CORS headers.

If a middleware returns without calling `next.run()`, the pipeline stops and commits whatever response was written to `ctx`.

### 3. Routing
The `Router` matches the HTTP method and decoded path:
- If no route matches the path at all, `HttpPipeline` throws `404 Not Found`.
- If the path exists for other HTTP methods, `HttpPipeline` sets the `Allow` header and throws `405 Method Not Allowed`.

### 4. Route middleware & Guards
Once a route matches, its route-level middlewares and `@UseGuards(...)` guards execute in order.
- A `Guard` returning `false` throws `HttpStatusException(403, ...)`.
- A `Guard` throwing `HttpStatusException.unauthorized(...)` produces `401`.

### 5. Interceptors (pre-handler)
Interceptors wrap the route invocation in a strict, predictable order:
1. **`RateLimitInterceptor`** (`@RateLimit`) — runs first so refused `429` requests do zero downstream work.
2. **`IdempotencyInterceptor`** (`@Idempotent`) — runs outside user interceptors so it caches and replays the final response body.
3. **Global interceptors** (`app.useInterceptor(...)`) — skipped for internal framework routes (`/health*`, `/docs`, `/_marlin`).
4. **Controller & method interceptors** (`@UseInterceptors(...)`) — controller-level first, then method-level.

### 6. Parameter binding, validation & access check
Inside the generated route lambda:
1. Path (`@Param`), query (`@Query`), header (`@Header`), form (`@Form`), JSON body (`@Body`), and custom `@ParamSource` parameters are extracted and converted.
2. Generated `<Request>_Validator` classes and parameter constraints run. Any failure throws `ValidationException` (`400 Bad Request` with `errors[]`).
3. Declarative access checks (`@Authenticated`, `@Roles`, `@Permission`, `@RoleGroup`, `@PermissionGroup`, `@SecondFactor`, and request-aware `Rule<T>`) verify the `Principal` (401 if unauthenticated, 403 if unauthorized).

### 7. Controller handler & async resolution
Your controller method runs. If it returns a `Promise<T>` or `CompletableFuture<T>`, the generated wiring awaits it on the virtual thread before proceeding. If the method is `@Transactional`, its generated subclass wraps execution in a database transaction.

### 8. Interceptors (post-handler)
As `invocation.proceed()` returns up the stack, interceptors can inspect or replace the returned object before it is serialized as JSON, add response headers (such as `Server-Timing`), or catch and translate exceptions.

### 9. Exception handling
Any `Throwable` thrown from middleware, guards, interceptors, validation, or the controller is caught by `HttpPipeline`:
- `ValidationException` → `400 Bad Request` Problem Details with `errors` array.
- `HttpStatusException` → its `responseStatus()` as RFC 9457 Problem Details (`application/problem+json`).
- Custom `ErrorHandler` (if registered via `app.errorHandler(...)`) → full control over the error response.
- Fallback → `500 Internal Server Error` Problem Details (hiding stack/message details unless `dev` profile or `marlin.http.expose-errors: true`).

### 10. Logging, observers & commit
`RequestLog` logs the final status and duration (health probes log at `DEBUG` so they don't flood `INFO` logs). Registered observers (such as the Dev UI request inspector) receive a `CompletedRequest` snapshot with SQL queries, and `ctx.commit()` flushes the response before `ctx.cleanup()` releases temporary resources.
