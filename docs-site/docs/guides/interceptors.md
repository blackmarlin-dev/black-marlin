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

## Idempotent routes

`@Idempotent` makes a route safe to retry. A client sends an `Idempotency-Key` header with a new
unique value per operation, and the same value when it retries. Black Marlin runs the handler
once and replays the stored response for retries.

```java
@Post
@Status(201)
@Idempotent
public Payment charge(@Body ChargeRequest request) {
    return payments.charge(request);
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
provided `IdempotencyStore` of your own works the same way. See [Redis](redis.md).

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
your `Db` is enough.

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
