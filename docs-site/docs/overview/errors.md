---
title: Exception handling
---

# Exception handling

Black Marlin comes with a built-in exceptions layer that catches unhandled exceptions across your application and converts them into structured **RFC 9457 Problem Details** (`application/problem+json`) responses.

```json
{
  "type": "about:blank",
  "title": "Not Found",
  "status": 404,
  "detail": "User 8f14e45f-ea39-4a12-9b1c-000000000001 not found"
}
```

## Throwing `HttpStatusException`

In controllers, services, guards, or middleware, throw `HttpStatusException` to abort the request with a specific HTTP status code and message:

```java
import dev.blackmarlin.core.http.HttpStatusException;

@Injectable
public class UsersService {

    private final Users users;   // the users repository

    public UsersService(Users users) {
        this.users = users;
    }

    public User findById(UUID id) {
        return users.findById(id)
            .orElseThrow(() -> HttpStatusException.notFound("User " + id + " not found"));
    }
}
```

`HttpStatusException` includes convenient static factory methods for common statuses:

| Factory / Constructor | Status |
| --- | --- |
| `HttpStatusException.badRequest(msg)` | `400 Bad Request` |
| `HttpStatusException.unauthorized(msg)` | `401 Unauthorized` |
| `HttpStatusException.notFound(msg)` | `404 Not Found` |
| `HttpStatusException.conflict(msg)` | `409 Conflict` |
| `new HttpStatusException(status, msg)` | Any HTTP status code (e.g., `403`, `422`, `429`, `502`) |

To keep domain exceptions free of HTTP types, give them a status with `@ErrorStatus` instead. See [Your own exceptions](#your-own-exceptions).

### Hiding internal details in production

`HttpStatusException` distinguishes between `getMessage()` (for server logs) and `detail()` (for the HTTP client). In the `dev` profile (or when `marlin.http.expose-errors: true`), the full exception message is sent to the client. In production, unhandled exceptions return `500 Internal Server Error` with a safe generic detail:

```json
{
  "type": "about:blank",
  "title": "Internal Server Error",
  "status": 500,
  "detail": "Unexpected error. See the server log."
}
```

## Built-in automatic errors

Black Marlin automatically translates framework and data-layer errors into Problem Details:

- **Validation errors (`ValidationException`)**: Returns `400 Bad Request` with an `errors` array listing every invalid field and message. See [Validation & parameter binding](validation-and-binding.md).
- **Missing or malformed JSON**: Returns `400 Bad Request`; a non-JSON `Content-Type` returns `415 Unsupported Media Type`.
- **Unmatched route / method**: Returns `404 Not Found` when no route matches the path, or `405 Method Not Allowed` with an `Allow` header when the path exists for other HTTP methods.
- **Access denied**: Missing/invalid credentials return `401 Unauthorized` with `WWW-Authenticate`; insufficient roles/permissions or a `false` guard return `403 Forbidden`.
- **Database constraint violations**: In `marlin-data`, unique, foreign-key, or check constraint violations and stale `@Version` optimistic locking conflicts are mapped to `409 Conflict`.
- **A database that's down**: no connection free, a refused connection, or a server shutting
  down answers `503 Service Unavailable` with `Retry-After: 5`. Other database errors answer 500.

### What Marlin's exceptions answer

Uncaught in a route or an rpc, unless a mapper or `@ErrorStatus` of yours answers first:

| Exception | Module | HTTP | gRPC |
| --- | --- | --- | --- |
| `HttpStatusException` | core | its status | the matching code |
| `ValidationException` | core | 400, or 409 for a taken value | `INVALID_ARGUMENT`, `ALREADY_EXISTS` |
| `HttpCallException`, another service failed | marlin-client | 502; 504 for `Timeout` | `INTERNAL`; `DEADLINE_EXCEEDED` |
| `DatabaseException`: `DataException`, `MongoDataException` | core, marlin-data, marlin-mongo | 503 when `unavailable()`, else 500 | `UNAVAILABLE`, else `INTERNAL` |
| `LockUnavailable` | marlin-locks | 409 | `ABORTED` |
| `ObjectNotFoundException` | marlin-storage | 404 | `NOT_FOUND` |
| `GrpcException` | marlin-grpc | 500 | its code |
| `StorageException`, `MailException`, `EventPublishException`, `TemplateException` | their modules | 500 | `INTERNAL` |

`DatabaseException` is the parent of every store's exception, so one mapper covers Postgres and
MongoDB. Its message can hold SQL and values, so outside dev the client only gets "The database
is unavailable. Try again shortly." or the generic 500 detail:

```java
public final class DatabaseErrors implements ErrorMapper<DatabaseException> {

    @Override
    public ErrorAnswer map(DatabaseException e) {
        return e.unavailable()
            ? ErrorAnswer.status(503).detail("Orders are paused. Try again shortly.")
            : ErrorAnswer.status(500).detail("We couldn't save that. Try again.");
    }
}
```

`marlin.data.retry-after` sets the `Retry-After` value (a duration, `5s` by default). A mapper's
own answer has no `Retry-After` unless you add it in a middleware.

## Your own exceptions

A service can throw its own exception and still answer the right status, without extending
`HttpStatusException`. The same exception answers the matching gRPC code when it's thrown from an
rpc.

### A status: `@ErrorStatus`

Most exceptions only need a status. Start here:

```java
@ErrorStatus(value = 404, title = "Order not found")
public class OrderNotFound extends RuntimeException {
    public OrderNotFound(UUID id) {
        super("No order " + id + ".");
    }
}
```

```json
{
  "type": "about:blank",
  "title": "Order not found",
  "status": 404,
  "detail": "No order 8f14e45f-ea39-4a12-9b1c-000000000001."
}
```

- The exception's message is the `detail` in every profile. Marking the class says its messages
  are safe to show, so don't put secrets or internals in them.
- `title` defaults to the status's reason, such as "Not Found". `type` is a URI naming the kind of
  error, such as `https://acme.dev/errors/order-not-found`, and defaults to `about:blank`.
- Subclasses answer the same, unless they have an `@ErrorStatus` of their own.
- The build fails on a status outside 400–599, on a class that isn't an exception, and on a
  `type` that isn't a URI. It writes a small `OrderNotFound_ErrorRules` class beside the
  exception, which the app loads at startup; nothing reads annotations at runtime.

### A shaped answer: `ErrorMapper`

When the answer needs more than a status, write a mapper and list it in a module's `providers`:

```java
public final class PaymentErrors implements ErrorMapper<PaymentDeclined> {

    @Override
    public ErrorAnswer map(PaymentDeclined e) {
        return ErrorAnswer.status(402)
            .type("https://acme.dev/errors/declined")
            .title("Payment declined")
            .with("retryAfter", e.retryAfter());
    }
}
```

```json
{
  "type": "https://acme.dev/errors/declined",
  "title": "Payment declined",
  "status": 402,
  "detail": "The card was declined.",
  "retryAfter": 30
}
```

- Without `.detail(...)`, the exception's message is the detail.
- A mapper answers for its exception and its subclasses, across the whole app. The build reads
  the exception from `implements ErrorMapper<PaymentDeclined>`, and fails when two mappers map
  the same exception.
- For an exception, the nearest class up its hierarchy that has a mapper or an `@ErrorStatus`
  answers. On the same class, the mapper wins.
- A mapper that throws or returns null is logged, and the exception answers as if it had none.

### Over gRPC

From an rpc, the status becomes a gRPC code as in the [gRPC guide](../microservices/grpc.md#errors)
(404 is `NOT_FOUND`, other 4xx without a code of their own are `FAILED_PRECONDITION`). The
detail is the status description. The title, the type and the extra members travel as a
`google.rpc.ErrorInfo` detail: `reason` is the title, `domain` is the type, and the members are
the `metadata`, as text.

### Where the answers show

Add the exception to the controller method's `throws`, checked or not, and the build records
what it answers for that route:

```java
@Get("/{id}")
public Order find(@Param UUID id) throws OrderNotFound {
    // orders is the controller's service
    return orders.find(id).orElseThrow(() -> new OrderNotFound(id));
}
```

- **OpenAPI** lists the status as a response, with the title and the exception's name.
- **`marlin routes`** adds an ERRORS column: `404 OrderNotFound`, or `PaymentDeclined (PaymentErrors)`
  when a mapper answers it. `marlin routes --json` has each route's `errors`.
- **The Dev UI's Routes section** shows the same under each handler.
- **The TypeScript client** exports `errors`, so `ApiError.is(e, errors.OrderNotFound)` matches
  it ([frontend client](../apis/typescript-client.md#errors-a-route-declares)).
- **`marlin contract check --requested`** warns when the contract lists a 4xx the route won't give
  ([API contracts](../apis/openapi.md#check-backend-progress-against-the-contract)).

A mapper decides its status when it runs, so its exceptions are listed with the mapper's name but
not as a response or in the client's `errors`. Exceptions with neither a status nor a mapper
answer 500 and aren't listed.

### Jobs and events: `@NotRetryable`

A queue job or a Kafka consumer that throws is tried again, up to its attempts. When a retry
can't succeed, say so on the exception, and it fails at once: the job goes to the failed list,
the event to the dead-letter topic.

```java
@NotRetryable
public class CustomerGone extends RuntimeException { ... }
```

- Subclasses count too.
- On an exception that also answers over HTTP, `@ErrorStatus(value = 410, retry = false)` says
  the same without a second annotation.
- `PermanentFailure` from `marlin-queue` is still there, for a job that has no exception of its
  own to throw.

## The last resort: `onError`

For anything nothing else answers (not Marlin's own exceptions, and with no `@ErrorStatus` or
mapper), register a handler on `MarlinApp`. If it writes no response, the request answers 500:

```java
Marlin.create(AppModule.class, args)
    .onError((error, ctx) -> {
        if (error instanceof PaymentDeclinedException declined) {
            ctx.status(402)
               .header("Content-Type", Problem.CONTENT_TYPE)
               .json(Map.of(
                   "type", "https://example.com/probs/payment-declined",
                   "title", "Payment Declined",
                   "status", 402,
                   "detail", declined.getMessage(),
                   "code", declined.declineCode()
               ));
            return;
        }
        // Fallback to standard 500
        ctx.status(500)
           .header("Content-Type", Problem.CONTENT_TYPE)
           .json(Problem.of(500, "Unexpected error"));
    })
    .listen();
```

The order is: your exceptions' `ErrorMapper`s and `@ErrorStatus`, then `ValidationException`
and `HttpStatusException`, then `onError`, then 500. Prefer `@ErrorStatus` or a mapper to
`onError` for your own exceptions, since they also answer over gRPC.

## Testing

An error is a response like any other: check its status, its content type and the problem's
fields. From the [First steps](../introduction/first-steps/bookmarks-in-postgres.md) app:

```java
package com.example.shelf.bookmarks.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class MissingBookmarkTest {

    @Test
    @SuppressWarnings("unchecked")
    void aMissingBookmarkIsAProblem(TestClient client) {
        var response = client.as(TestUser.of("ada")).get("/bookmarks/0190a2b4-0000-7000-8000-000000000000");
        assertEquals(404, response.status());
        assertEquals("application/problem+json", response.header("Content-Type").orElseThrow().split(";")[0]);

        var problem = (Map<String, Object>) response.json();
        assertEquals(404, ((Number) problem.get("status")).intValue());
    }
}
```

```json
{
  "type": "about:blank",
  "title": "Not Found",
  "status": 404,
  "detail": "Bookmark 0190a2b4-0000-7000-8000-000000000000 not found"
}
```

Code that throws can be tested without HTTP too: an `HttpStatusException` and an exception with
`@ErrorStatus` are ordinary exceptions, and `HttpStatusException.status()` returns the status.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `ResponseStatusException` | `HttpException`, `NotFoundException` | `HttpStatusException`, `HttpStatusException.notFound(...)` |
| `@ResponseStatus` on an exception class | A class extending `HttpException` | [`@ErrorStatus`](#a-status-errorstatus) on any exception |
| `@ControllerAdvice` with `@ExceptionHandler` | An exception filter, `@Catch()` | An [`ErrorMapper`](#a-shaped-answer-errormapper) in `providers` |
| `ProblemDetail` (opt in) | A JSON body you shape | RFC 9457 problem details, always |
| `server.error.include-message` | Filters decide | `marlin.http.expose-errors`; on in `dev` |

## When it fails

**`@ErrorStatus` is on a class that isn't an exception:**

```text
Oops.java:6: error: @ErrorStatus goes on an exception class, but Oops isn't one. Make it
  extend RuntimeException (or Exception), or remove @ErrorStatus.
```

**The status isn't an error status:**

```text
Oops.java:6: error: @ErrorStatus(200) on Oops isn't an error status. Use one from 400 to
  599: 4xx when the caller can fix it, such as 404 or 409, and 5xx when the app can't do
  it now.
```

## Related pages

- [Validation & parameter binding](validation-and-binding.md): the 400 a failed check answers
- [Access rules](../security/access-rules.md): the 401 and 403 answers
- [Logging](../techniques/logging.md): how errors appear in the log, with the request id
- [gRPC](../microservices/grpc.md): the status codes the same exceptions answer over gRPC
