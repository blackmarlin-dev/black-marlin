---
title: Middleware
---

# Middleware

Middleware is a function that runs **before** the route handler. Middleware functions have access to the request and response `Context` and the `Next` continuation in the application's request-response cycle.

```mermaid
flowchart LR
  Req["Incoming Request"] --> M1["Global Middleware 1"]
  M1 --> M2["Global Middleware 2"]
  M2 --> Router["Router Match"]
  Router --> Guards["Route Middleware & Guards"]
  Guards --> Handler["Interceptors & Handler"]
```

Black Marlin middleware functions can perform the following tasks:
- Execute any code before or after the downstream pipeline runs (e.g., request timing, logging, setting correlation headers).
- Modify the `Context` (add request attributes, set response headers, inspect paths).
- End the request-response cycle early by writing a response and **not** calling `next.run()`.
- Call `next.run()` to pass control to the next middleware or router.

## Writing middleware

`Middleware` is a `@FunctionalInterface` in `dev.blackmarlin.core.http`:

```java
@FunctionalInterface
public interface Middleware {
    void handle(Context ctx, Next next) throws Exception;
}
```

Here is a simple timing middleware:

```java
Middleware timing = (ctx, next) -> {
    long start = System.nanoTime();
    try {
        next.run();
    } finally {
        long ms = (System.nanoTime() - start) / 1_000_000;
        ctx.header("X-Response-Time", ms + "ms");
    }
};
```

### Short-circuiting a request

To stop a request in middleware, write a response on `ctx` (or throw an `HttpStatusException`) and return without calling `next.run()`:

```java
Middleware maintenanceMode = (ctx, next) -> {
    if (isInMaintenance()) {
        throw new HttpStatusException(503, "Service is under maintenance");
    }
    next.run();
};
```

## Applying middleware

Register global middleware on `MarlinApp` in `Main.java`:

```java
void main(String[] args) {
    Marlin.create(AppModule.class, args)
        .use(Middlewares.requestLogger())
        .use(Middlewares.cors().allowOrigins("https://app.example.com").build())
        .listen();
}
```

Global middleware runs for every request in the order added, **before** routing.

### Path-scoped middleware

Use the two-argument `.use(prefix, middleware)` overload to run middleware only for paths under a given prefix:

```java
Marlin.create(AppModule.class, args)
    .use("/api/webhooks", signatureVerifier)
    .listen();
```

If `ctx.path()` equals `/api/webhooks` or starts with `/api/webhooks/`, `signatureVerifier` runs; otherwise `next.run()` is called immediately.

## Built-in middleware

`dev.blackmarlin.core.http.Middlewares` ships ready-made middleware:

| Helper | Purpose |
| --- | --- |
| `Middlewares.requestLogger()` | Logs each completed request (`GET /users/1  200  3 ms`) with its status and duration after error handling. Add it first so it times all other middleware. |
| `Middlewares.cors()` | Fluent builder for CORS headers (`allowOrigins`, `allowMethods`, `allowHeaders`, `allowCredentials`, `maxAge`) and `OPTIONS` preflight handling. |

## Middleware vs Guards vs Interceptors

| Mechanism | When it runs | Sees matched route / handler? | Sees return value before JSON? | Typical use case |
| --- | --- | --- | --- | --- |
| **Middleware** | Before routing (global) or before handler | Global: No. Route: Yes | No | Request logging, CORS, body/header inspection, raw short-circuiting |
| **Guards** | After routing, before interceptors and handler | Yes | No | Authentication, role/permission checks, `canActivate` |
| **Interceptors** | Wraps parameter binding, validation, and handler | Yes (`Invocation`) | **Yes** | Response wrapping, caching, rate limiting, idempotency, timing |

See [Request lifecycle](../fundamentals/request-lifecycle.md) for the exact execution sequence.
