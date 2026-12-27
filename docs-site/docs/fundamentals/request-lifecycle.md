---
title: Request lifecycle
---

# Request lifecycle

Every HTTP request goes through the same steps in the same order. Knowing the order tells you
where cross-cutting code belongs: middleware for every request, a guard to refuse a caller, an
interceptor to wrap the handler, an error mapper to shape a failure.

```mermaid
flowchart TD
  Req["Request, on its own virtual thread"] --> GM["1. Global middleware (app.use)"]
  GM --> R["2. Routing"]
  R --> Acc["3. Access check, then guards"]
  Acc --> Int["4. Interceptors: rate limit, idempotency, global, the route's own"]
  Int --> Bind["5. Binding, validation and Rule checks"]
  Bind --> H["6. Your method"]
  H --> Res["7. The response: JSON, status, ETag, compression"]
  Res --> Log["8. Request log, Dev UI, send"]

  R -. "400, 404, 405" .-> Err["Errors: Problem Details"]
  Acc -. "401, 403" .-> Err
  Int -. "429, 409" .-> Err
  Bind -. "400, 403" .-> Err
  H -. "exception" .-> Err
  Err --> Log
```

## 1. Global middleware

The request gets a virtual thread of its own, so a handler can block on a database or an HTTP
call without holding up others. `Context.current()` returns the request anywhere on that thread,
and in tasks started with `async(...)`.

Middleware registered with `app.use(...)` runs first, in the order it was added, before Marlin
knows which route matches. `app.use("/admin", ...)` limits one to a path prefix.
`marlin new` adds `Middlewares.requestLogger()`, which starts the request's clock here so the
logged time covers everything after it. Middleware that doesn't call `next.run()` ends the
request with whatever it wrote: see [Middleware](../overview/middleware.md#short-circuiting-a-request).

## 2. Routing

The router matches the method and the decoded path:

- A path that could pass for another, such as one with `%2F` or `..`, answers 400
  ([Limits](servers.md#limits)).
- A path with no route answers 404.
- A path that has routes, but not for this method, answers 405 with an `Allow` header.

## 3. The access check, then guards

The route's [access rule](../security/access-rules.md) runs first: `@Authenticated`, `@Roles`,
`@Permission` and the rest. A caller who isn't signed in gets 401, and one without the role or
permission gets 403. `@Public` routes skip it.

Then the [guards](../overview/guards.md) named in `@UseGuards`, the controller's before the
method's. A guard that returns `false` answers 403. Since both run before the body is read, a
refused caller costs no parsing.

## 4. Interceptors

[Interceptors](../overview/interceptors.md) wrap everything after this point, in this order,
outermost first:

1. `@RateLimit`, so a refused request (429) does no other work.
2. `@Idempotent`, so a repeated request gets the stored answer of the first, after every other
   interceptor shaped it.
3. Global interceptors, from `app.useInterceptor(...)`. Marlin's own routes, such as `/health`,
   `/docs` and `/_marlin`, skip them.
4. The route's own `@UseInterceptors`, the controller's before the method's.

## 5. Binding, validation and `Rule` checks

The generated route lambda reads each parameter: `@Param`, `@Query`, `@Header`, `@Form`,
`@Body` and your own parameter sources. It binds every one before checking any, then runs the
constraint checks, so one 400 lists every problem in its `errors`. A body in the wrong media
type answers 415.

A request-aware [`Rule`](../security/access-rules.md), such as "callers may read their own
orders", runs here rather than in step 3, since it needs the bound values. It answers 403.

## 6. Your method

Your method runs with the bound arguments. If it returns a `Promise<T>` or a
`CompletableFuture<T>`, the lambda waits for it on the request's virtual thread. A
[`@Transactional`](../overview/interceptors.md#transactions) method runs inside its generated
subclass, which commits when it returns and rolls back when it throws.

## 7. The response

What the method returns is written as JSON with 200, or 204 when it returns nothing; `@Status`
and `Response<T>` change that ([Controllers](../overview/controllers.md)). Then, for a GET,
Marlin adds an [ETag](servers.md#etags) and answers 304 if the caller already has this body, and
[compresses](servers.md#compression) the body if compression is on.

## 8. Logging and sending

The request logger writes one line with the final status and time; health probes are logged at
DEBUG, so they don't fill the log. The [Dev UI](dev-mode.md) records the request with the SQL it
ran. Then the response is sent, and any files the request uploaded to temporary storage are deleted.

## When something throws

Whatever step throws, the error becomes one [Problem Details](../overview/errors.md) response
(`application/problem+json`). Marlin tries these in order and uses the first that applies:

1. Your `@ErrorStatus` exceptions and `ErrorMapper` providers.
2. `ValidationException`: 400, with `errors`.
3. `HttpStatusException`: its status.
4. Your `onError` handler, if you set one with `app.onError(...)`.
5. A database that's down: 503, with `Retry-After`.
6. Anything else: 500, with the stack trace in the log. Outside the `dev` and `test` profiles,
   the response doesn't say what failed.

The request log and the Dev UI see the error response like any other.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| Servlet `Filter` | Middleware | Middleware (step 1) |
| Spring Security's filter chain | Guards | The access check and guards (step 3) |
| `HandlerInterceptor`, AOP advice | Interceptors | Interceptors (step 4) |
| Argument resolvers and `@Valid` | Pipes | Binding and validation (step 5) |
| `@ControllerAdvice` | Exception filters | `@ErrorStatus`, `ErrorMapper` and `onError` |

The order matches NestJS's: middleware, guards, interceptors, pipes, the handler. As there, an
interceptor runs before the body is bound, so it can't assume the body is valid.

## Related pages

- [Middleware](../overview/middleware.md), [Guards](../overview/guards.md) and
  [Interceptors](../overview/interceptors.md): writing each one
- [Validation and binding](../overview/validation-and-binding.md): the parameter annotations
- [Errors](../overview/errors.md): shaping error responses
- [Compile-time wiring](compile-time-wiring.md): the generated route lambdas
