# 0082. Database errors: one exception for every store, and 503 when the database is down

**Status:** accepted; built · **Date:** 2026-12-27 · **Builds on:** [0047](0047-mongodb-in-marlin-mongo.md), [0048](0048-one-database-of-each-kind.md), [0051](0051-your-exceptions-mapped-once.md)

## Context
Each kind of outside failure reaches application code as its own exception:

| Failure | Thrown now | Uncaught in a route |
| --- | --- | --- |
| A call to another service over HTTP | `HttpCallException`: `Status`, `Timeout`, `Unreachable`, `BadBody` | 502, or 504 for a timeout |
| Postgres, MySQL or Oracle | `DataException` (marlin-data), with `sqlState()` and `constraint()` | 500; a duplicate in a unique column is 409 |
| MongoDB | the driver's `MongoException` | 500; a duplicate key is 409 |
| gRPC, Kafka, mail, storage, webhooks | `GrpcException`, `EventPublishException`, `MailException`, `StorageException`, `WebhookDeliveryException` | 500 unless mapped |

The HTTP client is the model: one sealed type, a subtype per kind of failure, an answer that
tells the caller which dependency failed without what it said, and the full detail in the log.
The database falls short of it in two ways.

- **Two stores, two types.** An app with Postgres and MongoDB (ADR 0048) has to catch
  `DataException` and `com.mongodb.MongoException`, and an `ErrorMapper` (ADR 0051) has to be
  written twice. The second is the driver's own type, so the app's code depends on the driver.
- **A database that's down answers 500.** `Db` already knows when it is: "Cannot connect to
  ...", "No database connection free after N ms", and SQLSTATE class `08` (connection
  exceptions). The request answers 500, which says the server is broken, when the honest answer
  is 503: try again shortly. Load balancers and clients with retries treat the two
  differently. `/health/ready` already reports the database down at the same moment.

Asked during the recipes work: should there be a `DatabaseException`, a `NetworkException`, and
should they extend `HttpStatusException`?

## Decision

### 1. `DatabaseException` in core, the parent of every store's exception
```java
package dev.blackmarlin.core.errors;

/** A database failed: the store couldn't be reached, or refused or failed a statement. */
public abstract class DatabaseException extends RuntimeException {
    /** The store, such as "postgres" or "mongodb". */
    public abstract String store();
    /** Whether the database couldn't be reached or had no connection free: try again later. */
    public abstract boolean unavailable();
}
```
- `DataException` extends it. Its name, constructor and methods stay, so no app code changes.
  `unavailable()` is true for a failed connect, a pool with no connection free in time, and
  SQLSTATE class `08`, `53300` (too many connections), `57P01` and `57P03` (shutting down,
  starting up).
- marlin-mongo gets `MongoDataException extends DatabaseException`, wrapping the driver's
  exception, with `code()` (the server's error code) and `unavailable()` true for a timeout
  choosing a server, a socket error and "not primary". Every repository and `Mongo` call wraps
  what the driver throws; the driver's type stays the cause.
- It lives in core because marlin-mongo doesn't depend on marlin-data, and shouldn't pull in
  JDBC to share a parent. Core gains one small class, as it has `HttpStatusException`.
- Later stores (MySQL and Oracle through marlin-data, ADR 0048) are covered by `DataException`.

### 2. It doesn't extend `HttpStatusException`
`HttpStatusException` means "answer the client with this status". A database error is the
server's business, and its message holds SQL and values the client must never see. Making it an
`HttpStatusException` would invite catching it as one and passing `getMessage()` on.
`HttpCallException` does extend it, but overrides `detail()` so only the service's name leaves.

There's no common parent for outside failures (a `NetworkException` over HTTP, gRPC, mail and
the database) either. Java has one superclass, and `HttpCallException` already uses it; an
interface can't be named in a `catch`. Each module's type, plus `DatabaseException` for stores,
is what an app catches.

### 3. Uncaught, an unavailable database answers 503
- HTTP: `503 Service Unavailable`, `Retry-After: 5` (`marlin.data.retry-after`), and the detail
  "The database is unavailable. Try again shortly." The log gets the full message once, at
  WARN, with the store and the request; other database errors stay 500 at ERROR, as now.
- gRPC: `UNAVAILABLE`, the status gRPC clients retry.
- Consumers and workers: an unavailable database is retried with their backoff, as any failure
  is now.
- An `ErrorMapper<DatabaseException>`, an `@ErrorStatus` subclass or `app.onError` still comes
  first (ADR 0051's order), so an app can answer differently.
- In `dev` (or with `marlin.http.expose-errors: true`) the detail is the full message, as for
  other errors.

### 4. The Errors page lists what Marlin throws
`docs-site/docs/overview/errors.md` gains a table: each exception Marlin throws, its module,
what it answers uncaught over HTTP and gRPC, and whether consumers retry it. The Data and MongoDB
pages show catching `DatabaseException` once for both stores.

## Plan
One commit for each, each with tests:
1. `DatabaseException` in core; `DataException` extends it, with `unavailable()` tested
   against each SQLSTATE and the pool timeout.
2. `MongoDataException`; repositories and `Mongo` wrap the driver's exceptions. Integration
   tests in `tests/mongo`: a duplicate is still 409, a stopped container gives `unavailable()`.
3. 503 and `UNAVAILABLE` for an unavailable database: tests with a pool of one held open, and
   with Postgres stopped under Testcontainers.
4. The Errors page table, and the Data and MongoDB pages.

Nothing in `marlin-metadata.json` or the CLI changes. OpenAPI doesn't list 503 on every route.

## As built (2026-12-27)
- Four commits, as planned. A `MongoDataException` message names the operation and the
  collection, such as "MongoDB failed reading orders: ", then the driver's message.
- The end-to-end test holds the only connection of a one-connection pool, since stopping the
  shared Postgres container would break the other test classes; `tests/mongo` points a
  repository at a port nothing listens on.
- Found on the way: a pooled connection the server ended (`57P01`) went back to the pool and
  failed the next request too. `Db` now closes any connection whose error is `unavailable()`.

## Not doing
- A `NetworkException` or `ExternalServiceException` parent over every module (section 2).
- Making database errors `HttpStatusException`s (section 2).
- Redis: it backs caches, locks and rate limits, each of which already decides what a Redis
  failure means. A later ADR can bring it under `DatabaseException` if apps need it.
- Retrying a statement inside Marlin when the database is unavailable. The caller, the consumer
  backoff or the client decides.

## Consequences
- One `catch (DatabaseException e)` or one mapper covers every store an app has.
- App code no longer sees `com.mongodb.MongoException`. Code that catches it today must catch
  `MongoDataException` (or `DatabaseException`) instead; before launch, that's only Marlin's own
  modules and tests.
- A database outage answers 503 with `Retry-After`, matching `/health/ready`, instead of 500.
  Dashboards that count 500s as bugs stop counting outages.
- Core grows by one class.
