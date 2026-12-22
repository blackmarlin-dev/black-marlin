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

public User findById(UUID id) {
    return repository.findById(id)
        .orElseThrow(() -> HttpStatusException.notFound("User " + id + " not found"));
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

You can also subclass `HttpStatusException` for domain-specific errors (for example, `OrderNotFoundException extends HttpStatusException`).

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

## Custom `ErrorHandler`

To customize how exceptions are formatted or logged—for instance, to map third-party exceptions to specific HTTP statuses or add custom fields to your error JSON—register an `ErrorHandler` on `MarlinApp`:

```java
Marlin.create(AppModule.class, args)
    .errorHandler((error, ctx) -> {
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

Note that `ValidationException` and `HttpStatusException` are handled by `HttpPipeline` before the custom `ErrorHandler` is invoked, ensuring consistent RFC 9457 responses for framework and domain HTTP errors.
