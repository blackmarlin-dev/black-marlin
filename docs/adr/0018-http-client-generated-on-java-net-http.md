# 0018. HTTP client: generated interfaces and a fluent client on java.net.http

**Status:** accepted; built · **Date:** 2026-12-18

## Context
Apps call payment providers, identity providers and their own other services. Spring offers
RestClient and HTTP interfaces, which are built from proxies at run time. NestJS offers axios
and undici, and Quarkus a REST client. Black Marlin rules out proxies and reflection in wiring.
Requests run on virtual threads, so a blocking call costs little. The JDK has had a solid HTTP/2
client since Java 11.

## Decision
- A new module, `marlin-client`, on `java.net.http`. It adds no HTTP library.
- **`@HttpClient("name")` interfaces.** They reuse the controller annotations: `@Get` and the
  other HTTP methods on methods; `@Param`, `@Query`, `@Header` and `@Body` on parameters.
- **Generated code.** The processor writes `<Interface>_Client`, one short method per call on
  `Http`, and checks the interface: placeholders, parameters, bodies and return types. Listing the
  interface in `providers` creates the client from `marlin.clients.<name>.*`.
- **Return types.** A method returns the decoded JSON, `Optional<T>` (empty on 404), `void`, text,
  bytes, a stream, a `Response` or a `Promise<T>`.
- **`Http`, the fluent client.** It's public for calls without an interface, and it carries
  interceptors, which see every attempt. A request signer, such as SigV4 for object storage, is
  an interceptor.
- **Failures are a sealed `HttpCallException`:** `Status`, `Timeout`, `Unreachable` and `BadBody`.
  Each extends `HttpStatusException`, so an uncaught one answers 502, or 504 for a timeout. Core
  gains `HttpStatusException.detail()`, what the caller is told, and `responseStatus()`, what the
  route answers. The caller learns which service failed, not what it said. The log, and the dev
  and test profiles, get the full message.
- **Retries.** Only calls that are safe to repeat are retried: idempotent methods, or calls with
  an `Idempotency-Key`. They are retried on 429, 502, 503, 504 and failed connections, with
  jittered exponential backoff, and `Retry-After` is honoured up to the maximum wait. A connection
  that never opened is retried for any method.
- **Timeouts and memory.** The timeout covers the whole answer, not just its headers. Bodies read
  into memory stop at 10 MB; `stream()` has no limit.
- **Requests.** Every call sends the request's `X-Request-Id`. The caller's `Authorization` is
  sent only with `forward-authorization: true`.
- **Dev UI.** Calls are recorded in the request's `QueryLog`, beside its SQL, without their
  query strings. `@QueryBudget` still counts SQL only.
- **Testing.** marlin-testing gains `StubServer`: a scripted stand-in service that records what
  it receives.
- **`marlin g client <name>`** writes the interface, its settings, `.env.example` and a test. It
  adds marlin-client to the build when missing.

## Consequences
- Clients are plain generated code, so a debugger steps through them like the app's own code.
- One `java.net.http.HttpClient` per named client keeps its own connection pool.
- No client-side load balancing, circuit breaker or response cache yet. A circuit breaker can be
  an interceptor once there's demand.
- Streaming request bodies (large uploads) wait for marlin-storage, which needs them.
- Fixing the router while testing this: a literal segment now beats a parameter at the first
  position where two matching routes differ. Before, the first declared route won whenever both
  had parameters.
