# 0018. HTTP client: generated interfaces and a fluent client on java.net.http

**Status:** Built · **Date:** 2026-12-18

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

## As built: http:// calls on Marlin's own HTTP/1.1 client (2026-12-29)
- A profile under ADR 0088's suites showed `java.net.http` handing each call to its selector
  thread and back, which cost more CPU than the call itself. `Http` now sends `http://` calls
  that go direct (no proxy, no HTTP/2 asked for) through `dev.blackmarlin.client.Http1`, the
  client written for marlin-gateway (ADR 0066), on the calling virtual thread.
- `https://` calls, calls through a proxy and `version(HTTP_2)` stay on `java.net.http`, for TLS
  and HTTP/2.
- Behaviour is kept from `java.net.http`:
  - redirects as `Redirect.NORMAL` (301/302 turn a POST into a GET, 303 is a GET, at most five
    hops, never from https to http); a redirect to `https://` carries on through java.net.http;
  - the same refusal, with the same message, for headers the client writes itself (`Host`,
    `Connection`, `Content-Length`, `Expect`, `Upgrade`);
  - the timeout bounds the whole call, or for `stream()`, the wait for the answer to begin;
  - gzip asked for and unpacked, and the size limit, as before.
- Pooled connections are dropped after 4 seconds idle. A call that isn't safe to repeat goes
  only on a connection checked, without blocking, to be still open, since java.net.http's
  selector used to notice a closed one.
