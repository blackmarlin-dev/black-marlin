---
title: Interceptors, idempotency and transactions
---

# Interceptors, idempotency and transactions

## Interceptors

An interceptor wraps a route handler, like a NestJS interceptor. It runs after middleware and
guards, around parameter binding, validation and the handler. Unlike middleware, it sees the
value the handler returned before it's written as JSON.

```java
@Injectable
public class EnvelopeInterceptor implements Interceptor {

    @Override
    public Object intercept(Invocation invocation) throws Exception {
        Object data = invocation.proceed();          // runs the handler
        return Map.of("data", data);                 // a different value replaces the body
    }
}
```

Apply it to a controller or a single route. The interceptor is a provider, so list it in the
module's `providers` (or import a module that exports it):

```java
@Controller("/orders")
@UseInterceptors(EnvelopeInterceptor.class)
public class OrdersController { ... }
```

`marlin g itc` writes an interceptor that passes the handler's value through, ready to fill in,
and lists it in the root module's `providers`:

```bash
marlin g itc timing
```

```text
Created src/main/java/com/example/shelf/timing/interceptor/TimingInterceptor.java
Registered TimingInterceptor in src/main/java/com/example/shelf/AppModule.java (providers)
Note: put @UseInterceptors(TimingInterceptor.class) on a controller or route, or add it to
  every route in Main with .useInterceptor(new TimingInterceptor())
```

For every application route, add it in `Main`. Health, docs and the Dev UI aren't affected.

```java
Marlin.create(AppModule.class, args)
    .useInterceptor(new TimingInterceptor())
    .listen();
```

Global interceptors run first, then the controller's, then the method's. What `intercept`
returns decides the response:

| The interceptor | The response |
| --- | --- |
| returns what `proceed()` returned | stays as the handler wrote it |
| returns another value | that value as JSON, with the handler's status |
| doesn't call `proceed()` and returns a value | that value as JSON (a cache hit, for example) |
| catches an exception from `proceed()` and throws another | the new error's problem response |

`invocation.handler()` names the route, such as `com.acme.orders.OrdersController#create`, and
`invocation.context()` gives the request.

The same interceptor can run around gRPC calls and Kafka consumers. Put `@UseInterceptors` on a
`@GrpcService` or a `@Consumer`, or name the kinds of call when adding it globally.
`app.useInterceptor(i)` alone is for routes only.

```java
app.useInterceptor(new TimingInterceptor(), Invocation.Type.HTTP, Invocation.Type.GRPC, Invocation.Type.EVENT);
```

`invocation.type()` says which kind of call it's in:

| | `HTTP` | `GRPC` | `EVENT` |
| --- | --- | --- | --- |
| `route()` | the route | throws | throws |
| `context()` | the request | the request the call runs as | throws: an event has no request |
| `details(...)` | empty | `GrpcContext`: method, metadata, deadline | `EventContext`: topic, key, headers, attempt |
| `payload()` | empty | the request message, if there's one | the event |
| `proceed()` returns | the JSON value | the reply, or null for a stream of replies | null |

An interceptor that reads `route()` or `context()` checks the type first; otherwise the error
names the handler and says what to do. See
[gRPC: guards and interceptors](../microservices/grpc.md#guards-and-interceptors) and
[Kafka: interceptors](../microservices/kafka.md#interceptors).

## Idempotent routes

`@Idempotent` makes a route safe to retry. A client sends an `Idempotency-Key` header with a new
unique value per operation, and the same value when it retries. Black Marlin runs the handler
once and replays the stored response for retries.

```java
@Authenticated
@Controller("/payments")
public class PaymentsController {

    private final PaymentService payments;

    public PaymentsController(PaymentService payments) {
        this.payments = payments;
    }

    @Post
    @Status(201)
    @Idempotent
    public Payment charge(@Body ChargeRequest request) {
        return payments.charge(request);
    }
}
```

| Request | Response |
| --- | --- |
| New key | Runs the handler; stores the response |
| Same key, same request | The stored response, with `Idempotent-Replayed: true` |
| Same key while the first request is still running | 409, with `Retry-After` |
| Same key, different body, method or path | 422 |
| No key | 400, or runs normally with `@Idempotent(required = false)` |

Errors aren't stored. An exception or a 5xx response releases the key, so the client can retry
with it. Responses are kept for 24 hours by default; change it with
`@Idempotent(ttl = "PT1H")`. Keys are scoped by route and by caller (the subject the authenticator
sets), so one caller can't replay another caller's response.

Idempotency runs outside every other interceptor, so it stores the final response. OpenAPI
documents the header and the 409 and 422 responses.

By default responses are kept in the app's memory, which suits one instance. With several
instances, `marlin add redis` provides `RedisIdempotencyStore`, and every instance uses it; a
provided `IdempotencyStore` of your own works the same way. See [Redis](../data/redis.md).

## Rate limits

`@RateLimit` caps how often a route may be called. Past the limit the caller gets 429 with
`Retry-After`, and the handler doesn't run.

```java
@Post("/sign-in")
@Public
@RateLimit(requests = 10, per = "PT1M", by = RateLimit.By.IP)
public Tokens signIn(@Body SignInRequest request) { ... }
```

`per` is an ISO-8601 duration of at least a second, such as `PT1M`, `PT15M` or `PT1H`. `by` says
whose requests are counted together:

| `by` | Counted per |
| --- | --- |
| `CALLER` (default) | Signed-in subject; anonymous requests by client address |
| `IP` | Client address. Use it on sign-in and register, before anyone is signed in |
| `ROUTE` | Everyone together, to protect something expensive |

On a controller, `@RateLimit` applies to each route without its own, and each route keeps its
own count. The build fails on `requests` below 1, a `per` that isn't a duration or is under a
second, and `@RateLimit` on a method that isn't a route or an rpc. On an rpc, the limit answers
`RESOURCE_EXHAUSTED` and sends no headers.

Counts use a sliding window: the previous window's count is weighed by how much of it still
overlaps, so a burst across a window's edge can't double the limit. Refused requests count too,
so a client that retries at once stays refused; it should wait for `Retry-After`. Every response
from the route carries:

| Header | Meaning |
| --- | --- |
| `RateLimit-Limit` | Requests allowed per window |
| `RateLimit-Remaining` | Requests left now |
| `RateLimit-Reset` | Seconds until the current window ends |

The rate limit runs before idempotency and every other interceptor, so refused requests do no
work. OpenAPI documents the 429 response and its headers, and `marlin routes` shows the limit.

Behind a load balancer or reverse proxy, every request comes from the proxy's address. List the
proxies so the app believes their `X-Forwarded-For` header:

```yaml
marlin:
  server:
    trusted-proxies: [10.0.0.0/8, 192.168.1.5]
```

`ctx.clientAddress()` is then the right-most `X-Forwarded-For` address that isn't a trusted
proxy, which is what `by = IP` counts. Without trusted proxies the header is ignored, since any
caller can send it. `ctx.remoteAddress()` is always the connection's own peer.

Counts live in the app's memory by default, so each instance counts separately. With several
instances, `marlin add redis` provides `RedisRateLimitStore` and every instance shares the count;
a provided `RateLimitStore` of your own works the same way, or set one with
`app.rateLimitStore(...)`.

## Transactions

`@Transactional` runs a method in one database transaction. It commits when the method returns
and rolls back when it throws, including checked exceptions.

```java
@Injectable
public class TransfersService {

    private final AccountsRepository accounts;

    public TransfersService(AccountsRepository accounts) {
        this.accounts = accounts;
    }

    @Transactional
    public void transfer(UUID from, UUID to, long amount) {
        accounts.debit(from, amount);    // both updates commit together,
        accounts.credit(to, amount);     // or neither does
    }
}
```

Every `Db` call made inside the method joins the transaction, on one connection, so repositories
don't need to pass a transaction around. A transactional method that calls another one, even on
`this`, joins the same transaction. On a class, `@Transactional` covers every public method it
declares.

The module needs a `Transactions` provider. `Db` is one, so importing the module that exports
your `Db` is enough. `Mongo` is one too (see [MongoDB](../data/mongodb.md#transactions)). When a module can
see both, name the one the class uses, such as `@Transactional(Mongo.class)`; the build asks for it.
A class runs its transactions on one store, and no transaction spans two.

### How it works

There's no proxy. The processor generates a subclass, `TransfersService_Transactional`, that
overrides each transactional method, and the wiring creates it in place of your class:

```java
@Override
public void transfer(java.util.UUID from, java.util.UUID to, long amount) {
    this.transactions.inTransaction(() -> {
        super.transfer(from, to, amount);
        return null;
    });
}
```

That's why the class and its transactional methods can't be `final` or `private`, and why the
build fails if they are, with the fix. The class must be listed in `providers`, not created by a
`@Provides` method. A method returning `Promise` can't be transactional, because the transaction
would end before the async work runs.

A transaction belongs to the thread that started it. Work handed to `async(...)` runs in its own
transactions.

## Testing

Call a route the interceptor wraps and check what it changed. This controller has
`@UseInterceptors(TimingInterceptor.class)`, and `TimingInterceptor` (the one in
[Interceptors](#interceptors)) adds a `Server-Timing` header:

```java
package com.example.shelf.reports;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import org.junit.jupiter.api.Test;

@MarlinTest(value = ReportsModule.class, properties = "reports.api-key=test-key")
class ReportsTimingTest {

    @Test
    void theResponseSaysHowLongItTook(TestClient client) {
        var response = client.withHeader("X-Api-Key", "test-key").get("/reports/daily");
        assertEquals(200, response.status());
        assertTrue(response.header("Server-Timing").orElseThrow().startsWith("app;dur="));
    }
}
```

An interceptor added to every route in `Main` with `.useInterceptor(...)` isn't in a test app
started from a module. Add it with `TestApp.builder(AppModule.class).configure(app ->
app.useInterceptor(new TimingInterceptor()))`, as for [middleware](middleware.md#testing).

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `HandlerInterceptor`, `ResponseBodyAdvice`, an `@Around` aspect | `NestInterceptor` | `Interceptor` |
| Registered in `WebMvcConfigurer.addInterceptors` | `@UseInterceptors(X)` | `@UseInterceptors(X.class)` |
| | `app.useGlobalInterceptors(new X())` | `.useInterceptor(new X())` in `Main` |
| `@Transactional` (a proxy) | `dataSource.transaction(...)` with TypeORM | `@Transactional`, compiled into a subclass |
| Nothing built in | Nothing built in | `@Idempotent` |
| Bucket4j or Resilience4j `@RateLimiter` | `@nestjs/throttler` | `@RateLimit` |

## When it fails

**The interceptor isn't in the module's providers**, nor exported by a module it imports:

```text
HelloController.java:14: error: Interceptor Timing isn't available in HelloModule. Add it
  to providers, or import a module that exports it.
```

**`@Idempotent` is on a method that isn't a route:**

```text
BookmarksService.java:42: error: @Idempotent goes on a route method. Add @Post, @Put,
  @Patch or @Delete to delete, or remove @Idempotent.
```

## Related pages

- [Guards](guards.md) and [middleware](middleware.md): the steps before interceptors
- [Request lifecycle](../fundamentals/request-lifecycle.md): the order everything runs in
- [Redis](../data/redis.md): idempotency keys and rate limits shared by several instances
- [Repositories and transactions](../data/repositories.md): `@Transactional` with `Db`
