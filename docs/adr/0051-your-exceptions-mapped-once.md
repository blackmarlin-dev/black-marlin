# 0051. Your own exceptions, mapped once for HTTP, gRPC, events and jobs

**Status:** accepted; built · **Date:** 2026-12-22 · **Builds on:** [0036](0036-kafka-events-and-outbox.md), [0037](0037-grpc-services-from-proto-files.md), [0050](0050-guards-and-interceptors-beyond-http.md)

## Context
Marlin already turns its own exceptions into answers:
- **HTTP:** an unhandled exception becomes an RFC 9457 problem. `HttpStatusException` carries
  its status, validation failures answer 400 with each violation, a declared `@Unique` answers 409
  naming the field, and anything else answers 500 without internals outside dev.
  `app.onError(handler)` replaces all of it with one handler.
- **gRPC:** the same exceptions map to status codes (400 to `INVALID_ARGUMENT`, 404 to
  `NOT_FOUND`, 409 to `ABORTED` and so on), with violations as rich error details.
- **Events:** a consumer that throws is retried with backoff, then sent to `<topic>.dlt`.
- **Jobs:** a worker that throws is retried; `PermanentFailure` fails the job at once.

What's missing is a way to say what *your* exceptions mean. A service that throws
`OrderNotFound` answers 500 unless it extends `HttpStatusException`, which ties domain code to
HTTP, or unless the app replaces the whole error handler. NestJS's exception filters
(`@Catch(OrderNotFound)`) and Spring's `@ExceptionHandler` cover this. Events have the same gap: a
consumer can't say "this will never succeed, skip the retries", which jobs can.

## Decision

### Most exceptions only need a status
- `@ErrorStatus` on an exception class gives its HTTP status and, optionally, the problem's
  `type` and `title`:

  ```java
  @ErrorStatus(value = 404, title = "Order not found")
  public class OrderNotFound extends RuntimeException { ... }
  ```

  The response is the usual problem with that status, the title, and the exception's message as
  `detail` (the message is shown in every profile, since the class was marked as safe to show).
  gRPC maps the status to a code as it does today, and the OpenAPI document lists the status for
  routes whose methods declare the exception in `throws`.
- The processor checks it's on a `Throwable` and that the status is 400–599, and writes a
  table of annotated classes into the generated wiring; subclasses inherit their parent's
  mapping, the nearest annotated class winning. No reflection at runtime.

### A mapper when the body needs shaping
- A provider implementing `ErrorMapper<E extends Throwable>` builds the answer for `E` and its
  subclasses:

  ```java
  public final class PaymentErrors implements ErrorMapper<PaymentDeclined> {
      public ErrorAnswer map(PaymentDeclined e) {
          return ErrorAnswer.status(402).title("Payment declined").with("retryAfter", e.retryAfter());
      }
  }
  ```

  `ErrorAnswer` holds the status, title, detail and extra problem members; HTTP writes it as a
  problem, gRPC as the mapped status with the members as error details.
- The processor reads `E` from the declaration (no reflection), refuses two mappers for the same
  type, and registers them in the module's wiring. A mapper is app-wide; the most specific type
  wins, and a mapper beats `@ErrorStatus`.
- `app.onError(handler)` stays as the last resort for anything nothing else mapped.

### Events and jobs: retry or not
- A `@NotRetryable` annotation on an exception class (or `@ErrorStatus` with `retry = false`)
  sends an event to the dead-letter topic at once, with the error, and fails a job at once.
  Queue's `PermanentFailure` becomes one such exception; Kafka gets the same behaviour, so the
  rule "this can't succeed" is said once.
- Statuses don't decide retries on their own: a 404 from a downstream call can be worth retrying
  in a consumer. Only the annotation does.

### Where the mapping shows
- The Dev UI's Routes section lists each route's declared exceptions and what they answer.
- `marlin routes --json` and `marlin-metadata.json` gain the declared statuses, so the
  TypeScript client's error types and the contract check see them (`cli/src/metadata.rs` and the
  OpenAPI builder change together).

## Phases
1. `@ErrorStatus` and `ErrorMapper` for HTTP and gRPC, the processor checks and tests.
2. `@NotRetryable` for events and jobs.
3. Declared statuses in the metadata, OpenAPI, the TypeScript client and the Dev UI.

### Phase 1 as built (2026-12-23)
- `@ErrorStatus(value, title, type)` in marlin-annotations; `ErrorMapper<E>`, `ErrorAnswer`,
  `Errors` and the `ErrorRules` SPI in `dev.blackmarlin.core.errors`; `app.errors()`.
- **Changed from the decision:** the statuses aren't a table in the module wiring, since an
  exception can live in a jar with no module. For each `@ErrorStatus` class the build writes an
  `<Exception>_ErrorRules` class beside it (so package-private exceptions work too), listed in
  `META-INF/services/dev.blackmarlin.core.errors.ErrorRules`, as Kafka event types are. The app
  loads them when it's created. Mappers are registered by the module wiring, as decided.
- Resolution: the nearest class up the exception's hierarchy that has a mapper or a status
  answers; on one class, the mapper wins. A mapper that throws or returns null is logged and
  skipped. Answers are cached per thrown class.
- HTTP consults them before `ValidationException` and `HttpStatusException`; `onError` stays the
  last resort. A 5xx answer is logged as a warning, as `HttpStatusException`'s are.
- gRPC: the status's code, the detail as the description, and the type, title and members as a
  `google.rpc.ErrorInfo` detail (`domain`, `reason`, `metadata`).
- Build errors: not an exception, a status outside 400–599, a `type` that isn't a URI, an
  exception inside a private class, a mapper that doesn't name its exception, and two mappers for
  one exception. `ErrorAnswer` refuses a status outside 400–599 and members named like the
  problem's own.
- Also fixed: the exception-handling guide showed `.errorHandler(...)`; the method is `onError`.

### Phase 2 as built (2026-12-23)
- `@NotRetryable` (class retention, on types) and `@ErrorStatus(retry = false)`. The generated
  `<Exception>_ErrorRules` class registers `errors.notRetryable(X.class)`, so an exception with
  only `@NotRetryable` gets one too. The SPI was renamed from `ErrorStatuses` to `ErrorRules`
  for this, before anything outside the repo used it.
- `Errors.retryable(Throwable)` walks the thrown class's superclasses; a subclass of a
  not-retryable exception isn't retryable either.
- Queue: `Queues.errors(app.errors())` at startup, and `PermanentFailure` is registered as not
  retryable in those rules, so it works as before and is now one such exception. A job that
  throws one fails at once; the log says which class wasn't retryable.
- Kafka: the consumer loop asks the same rules, and a not-retryable failure goes to `<topic>.dlt`
  on its first attempt (`marlin-attempts: 1`), with a log line.
- Build errors: `@NotRetryable` on a class that isn't an exception, or inside a private class.

### Phase 3 as built (2026-12-23)
- Each route in `marlin-metadata.json` has `errors`: for each exception its method declares in
  `throws`, `{exception, status, title, type, mapper}`. The nearest `@ErrorStatus` or mapper up
  the hierarchy answers, the mapper winning on one class, as at runtime. Mappers can be listed by
  any module, so the entries are finished when the metadata is written. A mapper's status is
  code, so its entries carry the mapper's name and a null status. Exceptions with neither aren't
  listed. Older metadata has no `errors`; the CLI reads that as none.
- OpenAPI: each status becomes a response (the title and the exception's name, a problem body),
  joined to an existing response for that status; `x-marlin-errors` has the full list.
- `marlin routes`: an ERRORS column, and the entries in `--json`. `cli/src/metadata.rs` reads
  them; the OpenAPI builder in `marlin-openapi` changed with it.
- TypeScript client: an `errors` constant of the declared statuses (with type and title when
  set), the declared errors in each call's comment, and `ApiError.is(error, DeclaredError)` in
  the runtime.
- Dev UI: `/_marlin/api/routes` adds each route's `errors`; the Routes section shows them under
  the handler.
- `marlin contract check --requested` warns for a requested 4xx that no declared exception, and
  nothing Marlin answers on its own, gives. **Added to the decision**, which said only that the
  contract check would see the statuses.

## Not doing
- Filters scoped to one controller (`@UseFilters` in NestJS). An exception means the same thing
  wherever it's thrown; an interceptor (ADR 0050) can translate one locally if it must.
- Mapping by message text or pattern: types only.

## Consequences
- Domain code throws domain exceptions and stays free of HTTP types.
- The error answers become part of the contract the build knows, which the client and contract
  tools can use.
- Two ways to map (annotation, mapper) instead of one; the guide says to start with the
  annotation.
