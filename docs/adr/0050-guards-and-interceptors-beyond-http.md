# 0050. Guards and interceptors on gRPC services and Kafka consumers

**Status:** accepted; built · **Date:** 2026-12-22 · **Builds on:** [0015](0015-security-deny-by-default.md), [0036](0036-kafka-events-and-outbox.md), [0037](0037-grpc-services-from-proto-files.md)

## Context
Routes have NestJS's request pipeline: middleware, then `Guard`s (`@UseGuards`), then
`Interceptor`s (`@UseInterceptors`, or `app.useInterceptor` for every route), then binding,
validation and the handler. An interceptor gets an `Invocation` with the request `Context`, the
`Route` and `proceed()`, and can replace the result or translate an exception.

The other two ways into an app don't have it:
- **gRPC calls** already run "as a request": each call gets a `Context`, so authenticators,
  tenancy, audit and the access annotations (`@Public`, `@Authenticated`, `@Roles`, permissions)
  work as for routes. But `@UseGuards` and `@UseInterceptors` aren't read on a `@GrpcService`.
- **Kafka consumers** restore the publisher's tenant and request ID from the event's headers,
  retry with backoff and send what keeps failing to `<topic>.dlt`. Nothing runs around a
  `@Consumer` method.

So a timing, logging, caching or tenant-check interceptor written once for routes has to be
written again for gRPC and can't be written for consumers. NestJS's answer is one interceptor and
guard type for HTTP, microservices and WebSockets, with `ExecutionContext.getType()` telling them
apart. This is the "pre-request hooks" and "exception filters" part of NestJS's microservices docs
that Marlin doesn't have yet.

## Decision

### One interceptor type, told which kind of call it's in
- `Invocation` gains `type()`: `HTTP`, `GRPC` or `EVENT`, and accessors for each kind's details:
  - `context()` stays the request `Context`: an HTTP request, or the one a gRPC call runs in.
    For an event it's the context the consumer runs in (tenant and request ID restored).
  - `route()` stays for HTTP. For the other kinds it throws `IllegalStateException` naming
    `invocation.type()`, rather than returning null, so an HTTP-only interceptor applied to a gRPC
    service fails with a sentence, not a `NullPointerException`.
  - `grpc()` returns the `GrpcContext` (method, metadata, deadline); `event()` returns the
    `EventContext` (topic, partition, offset, key, headers, time, attempt). Both are `Optional`.
  - `handler()` names the method for every kind: `OrdersController#create`,
    `OrderGrpcService#placeOrder`, `BillingConsumer#on`.
- **What `proceed()` returns:**
  - gRPC unary calls: the reply message. An interceptor can return another message of the same
    type; a different type fails the call with `INTERNAL` and a log line naming the interceptor.
  - gRPC streaming calls: the interceptor runs around the whole call; `proceed()` returns null.
  - Events: null. A consumer method returns nothing, so there's nothing to replace.
- An exception thrown out of the chain is handled as it is today: mapped to a gRPC status, or
  retried and dead-lettered for an event. An interceptor can catch and translate it first.

### Where they apply
- `@UseInterceptors` on a `@GrpcService` class or rpc method, and on a `@Consumer` method or the
  class holding consumers. Order as for routes: global, then class, then method.
- `@UseGuards` on a `@GrpcService` class or rpc method. A guard returning false answers
  `PERMISSION_DENIED`; `HttpStatusException(401)` answers `UNAUTHENTICATED`, through the mapping
  gRPC already uses.
- **Guards on consumers are a build error.** An event has no caller to allow or deny; the
  publisher was checked when it published. The error says so and suggests an interceptor that
  skips the event if the rule is about the event's content.
- `app.useInterceptor(interceptor)` keeps applying to routes only, so existing interceptors don't
  start running on gRPC calls and events. `app.useInterceptor(interceptor, Invocation.Type...)`
  names the kinds: `app.useInterceptor(timing, HTTP, GRPC, EVENT)`.
- The processor checks the classes named (they implement `Guard` or `Interceptor` and are
  providers or have a public no-argument constructor), as it does for routes, and writes the
  chain into the generated wiring. No reflection or scanning.

### The ones Marlin ships
- `RateLimitInterceptor` and `QueryBudgetInterceptor` learn the gRPC kind (keyed by method).
  `IdempotencyInterceptor` stays HTTP only; it says so if applied elsewhere.
- The Dev UI's Routes section shows a gRPC method's guards and interceptors, and the Events
  section a consumer's interceptors, as Routes does for routes.

## Phases
1. `Invocation.type()` and the gRPC chain: `@UseGuards`, `@UseInterceptors`, typed global
   interceptors, the built-in interceptors on gRPC, the processor checks and their failing-build
   tests.
2. The consumer chain: `@UseInterceptors` on consumers, the guard build error, the Dev UI.

### Phase 1 as built (2026-12-22)
- `Invocation.type()`, `Invocation.of(type, context, handler, details, next)` for the kinds beyond
  HTTP, and `route()` throwing with the handler's name and the fix.
- **Changed from the decision:** core can't name marlin-grpc's `GrpcContext` or marlin-kafka's
  `EventContext`, so there are no `grpc()` and `event()` accessors. `invocation.details(GrpcContext.class)`
  returns the call's details as an `Optional`, and `details(EventContext.class)` will in phase 2.
- marlin-grpc runs the access check, then the guards (`Access denied by OpenHours.` as
  `PERMISSION_DENIED`), then the interceptors around the method, inside the call's `GrpcContext`
  scope. A unary reply that an interceptor replaces with the wrong type, or with null, is an
  `IllegalStateException` naming the interceptor, logged and answered `INTERNAL`.
- Order: the rpc's rate limit, then the app's gRPC interceptors, then its query budget, then the
  class's and the method's interceptors.
- `app.useInterceptor(i, Type...)` and `app.interceptors(type)`; `useInterceptor(i)` stays
  routes only.
- `RateLimitInterceptor` keys an rpc by its full method name, answers `RESOURCE_EXHAUSTED`, and
  sends no headers. `QueryBudgetInterceptor` is named by the rpc. `IdempotencyInterceptor` throws
  if it's run beyond HTTP, and `@Idempotent` on a gRPC service still fails the build.
- The generated wiring adds `.withGuards(List.of(...))` and `.withInterceptors(List.of(...))` to
  each rpc's `GrpcCalls` entry. Processor tests cover the wiring, a guard that isn't a `Guard`, an
  interceptor that isn't a provider, a zero rate limit and `@RateLimit` on a method that isn't an
  rpc. `GrpcChainTest` covers each case over a real call.
- The Dev UI list of guards and interceptors comes with phase 2, for rpcs and consumers together.

### Phase 2 as built (2026-12-23)
- `@UseInterceptors` on a `@Consumer` method or the class holding consumers. The wiring passes
  them as `List.of(...)` to `Consumers.consumer(...)`. marlin-kafka puts the app's event
  interceptors in front when the app starts. The chain runs inside the event's tenant scope, in
  the real consumer loop and in `TestEvents` alike.
- `@UseGuards` on a consumer method, or on a class that holds consumers, fails the build with the
  reason and the interceptor to write instead.
- **Changed from the decision:**
  - Consumers don't run in a request context, and events don't carry a request ID, so there's no
    context to give. For an event, `invocation.context()` throws, naming the consumer and pointing
    to `details(EventContext.class)`, as `route()` does.
  - An interceptor can't skip an event by its content without the event, so `Invocation` gained
    `payload()`: the event, or a gRPC call's request message when there's one. It's empty for HTTP.
- What an event interceptor returns is ignored. One that doesn't call `proceed()` skips the event,
  and the offset is committed.
- Dev UI: the Routes section shows an rpc's guards and interceptors under its handler, and the
  Events section shows a consumer's interceptors in its facts line. Both come from the running
  app (`/_marlin/api/grpc`, `/_marlin/api/events`), with the app's global interceptors included in
  the order they run. Routes don't list theirs: a route's guards are anonymous middleware.
- Tests: processor tests for wiring consumer interceptors, guards on a consumer method and class,
  and an interceptor that isn't a provider. `ConsumerChainTest` covers skipping, the tenant, the
  order, global interceptors by kind and the Dev UI endpoint. `GrpcChainTest` checks the rpc
  endpoint.

## Not doing
- WebSocket gateways: Marlin has no WebSockets yet; when it does, they join the same chain.
- Interceptors on queue workers and scheduled jobs. They run in the app's own process with no
  caller; ask again if users need them.
- Guards on outgoing calls (marlin-client already has its own client interceptors).

## Consequences
- One interceptor can time, log or check every way into the app.
- Interceptors that read `route()` need `type()` checks before they're applied beyond HTTP; the
  error tells their author.
- The processor's gRPC and Kafka generators grow a chain each, sharing the route generator's.
