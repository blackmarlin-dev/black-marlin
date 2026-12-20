# 0037. gRPC: services from `.proto` files, checked at build time, on the Helidon engine

**Status:** accepted; built (G1–G3) · **Date:** 2026-12-19 · **Builds on:** [0013](0013-two-engines-and-protocols-on-helidon.md), [0015](0015-security-deny-by-default.md), [0032](0032-service-names-and-contracts.md)

## Context
ADR 0013 left protocols to the engines and the programming model to Marlin, with gRPC last in
its list. Services now call each other by name (ADR 0032) and publish events (ADR 0036). gRPC is
the other common way services talk: typed contracts shared across languages, streaming, and
deadlines.

What developers need, and where the usual options fall short:

- **One contract, many languages.** A gRPC service is defined in a `.proto` file that Go, Python
  and TypeScript teams also compile. The contract has to stay the `.proto` file, not something
  Java-only.
- **Plain handlers.** grpc-java's generated `ImplBase` classes hand every method a
  `StreamObserver`, even a unary call that returns one value. Forgetting `onCompleted()` or calling
  `onNext` twice fails at runtime. NestJS's `@GrpcMethod` loads the `.proto` file at runtime and
  checks nothing at build time.
- **The same rules as HTTP.** Access rules, authentication, tenancy, transactions and error
  handling shouldn't be rebuilt for a second protocol. In Spring that takes a third-party starter
  and its own security setup.
- **One server.** Running grpc-java's Netty server next to the HTTP engine means a second port, a
  second thread model and about 10 MB more of dependencies.

A spike on Helidon 4.5.8 (the engine Marlin already uses) showed:
- one port serves HTTP/1.1 routes and gRPC over cleartext HTTP/2;
- gRPC handlers run on virtual threads;
- Helidon's `GrpcRouting` takes grpc-java's `ServerServiceDefinition` and `ServerInterceptor`;
- Helidon's gRPC client returns an `io.grpc.Channel` that drives protoc-generated stubs.

The spike also turned up two quirks. The client needs TLS turned off explicitly for cleartext.
An unknown method returns `NOT_FOUND` where the gRPC spec says `UNIMPLEMENTED`.

## Decision

### A new module, `marlin-grpc`, on the Helidon engine
- It depends on `marlin-server-helidon`, `helidon-webserver-grpc` (which brings HTTP/2) and the
  grpc-java API and protobuf runtime, at the versions Helidon 4.5.8 uses. It installs through the
  `Feature` SPI. Core gains nothing.
- gRPC is served on the app's port. HTTP/1.1 clients are unaffected, and gRPC clients speak HTTP/2
  with prior knowledge. `marlin.grpc.port` moves gRPC to its own listener instead, for clusters
  that route the two differently.
- Ordinary routes can be reached over HTTP/2 too, since Helidon's HTTP/2 module serves both.
- On the JDK engine, an app with gRPC services fails at startup, naming the fix: "gRPC needs
  marlin-server-helidon: remove `marlin.server.engine: jdk`". `marlin add grpc` adds the Helidon
  engine when it's missing.
- TLS stays the engines' own step (ADR 0013). Until then, TLS for gRPC ends at the ingress or the
  mesh, as cleartext HTTP/2 inside the cluster is common.

### The contract is the `.proto` file
- `.proto` files live in `src/main/proto`. The Gradle protobuf plugin runs `protoc` with
  grpc-java's plugin when the app builds, generating the message classes and `GreeterGrpc` with
  its method descriptors. That's the standard toolchain, so the generated messages are the ones
  every gRPC Java library understands.
- Marlin doesn't write its own protobuf codec, for the same reason it doesn't write its own HTTP
  parser: the wire format is easy to get almost right.

### Services are classes checked against the descriptors
```java
@GrpcService(GreeterGrpc.class)
@Authenticated
public class Greeter {

    public HelloReply sayHello(HelloRequest request) {                 // unary
        return HelloReply.newBuilder().setMessage("Hello " + request.getName()).build();
    }

    public void listGreetings(HelloRequest request, Replies<HelloReply> replies) {   // server streaming
        for (String name : names) {
            replies.send(HelloReply.newBuilder().setMessage("Hello " + name).build());
        }
    }

    public Summary record(Requests<Point> points) { ... }                            // client streaming

    public void chat(Requests<Note> in, Replies<Note> out, GrpcContext context) { ... }  // both ways
}
```
- **Plain handlers.** Each rpc is a plain method named after it in lower camel case
  (`SayHello` → `sayHello`). It blocks on its virtual thread, the way HTTP handlers do (ADR 0013).
  A unary method returns its reply.
- **Streams.** `Replies<T>.send` blocks while the client is slow, so flow control works without
  callbacks. `Requests<T>` is an `Iterable<T>` that blocks for the next message and ends when the
  client finishes. The call completes when the method returns, and fails when it throws.
- **`GrpcContext`** is an optional last parameter. It carries the metadata (headers), the
  deadline, the caller's principal and the full method name.
- **Build checks.** The processor reads `GreeterGrpc`'s method descriptors at compile time: their
  generic types give each rpc's request and response, and their kind. It fails the build, naming
  the method to write, when:
  - an rpc has no method;
  - a method's parameters or return type don't fit the rpc's kind and messages;
  - a public method isn't an rpc;
  - the class isn't listed in a module.
- **Modules.** A `@GrpcService` class is an entry point, like a controller, so it goes in its
  module's `controllers`. It gets constructor injection, `@Transactional` and `@Cached` like any
  other class.
- **Generated wiring.** The processor generates `Greeter_Grpc`. It builds the
  `ServerServiceDefinition` from `GreeterGrpc`'s descriptors and calls the methods through
  `GrpcCalls`, which runs the access check, the context and the error mapping. It's readable, and
  has no reflection.

### The same rules as HTTP
- **Access is denied by default.** `@Public`, `@Authenticated`, `@Roles` and `@Permission` work
  on the class and its methods as on controllers (ADR 0015). An rpc with no rule fails the build.
  `@Permission(rule = ...)` rules receive the request message.
- **Authenticators.** The app's authenticators read gRPC metadata as headers, so bearer tokens
  (JWT, OIDC) and API keys work unchanged. Cookies, sessions and CSRF don't apply to gRPC, and
  using `@Idempotent` or `@Form` on a gRPC service fails the build, naming why.
- **Tenancy.** It follows the principal, as in HTTP (`Tenants.fromClaim`). `DataScope` is set for
  the call.
- **Errors.** They map from the HTTP status Marlin's exceptions already carry. Anything else is
  `INTERNAL`, with the detail only in `dev` and `test`, as for HTTP. Validation failures carry
  their field errors in the standard `google.rpc.BadRequest` details.

  | HTTP status | gRPC status |
  | --- | --- |
  | 400, 422 | `INVALID_ARGUMENT` |
  | 401 | `UNAUTHENTICATED` |
  | 403 | `PERMISSION_DENIED` |
  | 404 | `NOT_FOUND` |
  | 409 | `ABORTED` (`ALREADY_EXISTS` for a unique key) |
  | 412 | `FAILED_PRECONDITION` |
  | 429 | `RESOURCE_EXHAUSTED` |
  | 501 | `UNIMPLEMENTED` (also for unknown methods) |
  | 503 | `UNAVAILABLE` |
  | 504 | `DEADLINE_EXCEEDED` |

  `GrpcException(Status.Code, message)` sets any status directly.
- **Deadlines and cancellation.** A call whose deadline passes, or whose client cancels, has its
  handler's thread interrupted. Blocking JDBC and HTTP calls then stop.
- **Metrics.**
  - `grpc.server.calls` counts calls by method and status.
  - `grpc.server.duration` times them.
  - `grpc.server.messages` counts streamed messages.
- **Limits.** `marlin.grpc.max-message-size` (default 4 MB, gRPC's default) limits one message.

### Clients
```java
@Provides
@GrpcClient("billing")
static BillingGrpc.BillingBlockingStub billing(GrpcChannel channel) {
    return BillingGrpc.newBlockingStub(channel);
}
```
- **Service names.** `@GrpcClient("billing")` names the service, which resolves like HTTP
  clients: config, Kubernetes DNS or Consul (ADR 0032). The generated wiring passes a
  `GrpcChannel` for that name. The processor records the client, and the gRPC service it calls
  (from `BillingGrpc.SERVICE_NAME`), in the metadata.
- **The channel.** Each name gets one Helidon gRPC channel, with:
  - a default deadline, `marlin.grpc.clients.<name>.deadline` (10s);
  - TLS when the URL is `https`, using the JVM's trust store;
  - a bearer token from `OAuth2Tokens` when `marlin.grpc.clients.<name>.oauth2` names a client
    (ADR 0027);
  - metrics `grpc.client.calls` and `grpc.client.duration`.
- **Deadlines carry on.** A call made while handling a gRPC call gets the remaining deadline when
  that's shorter than its own.
- **No automatic retries.** Whether an rpc is safe to repeat is the caller's decision.
  `UNAVAILABLE` is reported as it is.

### Tests
- `TestApp.grpc(GreeterGrpc::newBlockingStub)` returns a stub connected to the test app's port.
  `.as(user)` signs its calls as a `TestUser`, as `app.client().as(user)` does for HTTP.
- `StubGrpc.start(service)` serves a hand-written `ImplBase` on a random port, for testing
  clients, like `StubServer` for HTTP. Tests point `marlin.grpc.clients.<name>.url` at it.

### Seeing it
- **Metadata.** `marlin-metadata.json` gains a `grpc` section, with `cli/src/metadata.rs` updated
  in the same change. It lists services with their full names, `.proto` files, classes and rpcs
  (kind, request, response, access), and gRPC clients with the services they call. The OpenAPI
  builder leaves gRPC out; JSON over HTTP for gRPC services belongs to a future gateway.
- **CLI.** `marlin routes` lists rpcs as `GRPC shop.Greeter/SayHello` with their access.
  `marlin security lock` and `diff` cover them, so an rpc that becomes more open fails the
  check.
- **Dev UI.** The Routes section lists rpcs.
- **Health and reflection.** The standard `grpc.health.v1` service reports the `/health/ready`
  checks, so Kubernetes' gRPC probes and load balancers work. The `grpc.reflection.v1` service
  is on in `dev` (`marlin.grpc.reflection`), so `grpcurl` and Postman can list and call rpcs
  without the `.proto` files.
- **Contract check.** `marlin contract check` (ADR 0032) compares a client's copy of a `.proto`
  file with the serving project's, by full service name. Errors are a removed rpc, a changed
  request or response type, and a field whose number or type changed. A removed field that isn't
  `reserved` is a warning.
- **Deployment files.** The Kubernetes Service port gains `appProtocol: kubernetes.io/h2c` when
  the app serves gRPC, so ingresses and meshes forward HTTP/2.

### `marlin add grpc` and `marlin g grpc`
- `marlin add grpc` adds:
  - the protobuf Gradle plugin, with `protoc` and grpc-java's plugin pinned in the version catalog;
  - `marlin-grpc`;
  - the Helidon engine if it's missing;
  - `src/main/proto`.
- `marlin g grpc greeter` writes:
  - `src/main/proto/.../greeter.proto`, with `java_package` under the base package and
    `java_multiple_files`;
  - the `@GrpcService` class with one rpc, listed in its module;
  - a test that calls it through `TestApp.grpc`.
- `marlin g grpc-client billing --proto path/to/billing.proto` copies the file into
  `src/main/proto` and writes the `@GrpcClient` provider.

## Alternatives considered
- **Java first: records as messages, with Marlin generating the `.proto` and the codec.** This
  fits Marlin's records everywhere. But it needs field numbers on every component, a protobuf
  codec of Marlin's own, and a `.proto` file generated for other languages that can still drift.
  It also can't call services whose `.proto` someone else owns. It could come later for
  Marlin-to-Marlin calls, generating `.proto` files from records.
- **grpc-java's `ImplBase` as the API.** No generated wiring, but `StreamObserver` everywhere and
  nothing checked at build time. Access rules would need a separate interceptor setup.
- **grpc-java's Netty server on a second port.** It's proven, but adds a second server, thread
  model and port, and ADR 0013 already gives protocols to Helidon.

## Phases
- **G1, serving:**
  - `marlin-grpc` with all four call kinds, the build checks (each with a failing-build test),
    access, errors, deadlines, `GrpcContext` and metrics;
  - one port or `marlin.grpc.port`, and the JDK engine's startup failure;
  - `TestApp.grpc`;
  - the metadata section, `marlin routes` and `security lock`;
  - `marlin add grpc` and `marlin g grpc`;
  - the guide and an e2e step.
- **G2, calling:** `@GrpcClient` channels by service name, deadlines that carry on, OAuth2 tokens,
  client metrics, `StubGrpc`, clients in `marlin services`, and `marlin g grpc-client`.
- **G3, tooling:** the health and reflection services, the Dev UI, `appProtocol` in the Kubernetes
  files, and `.proto` checks in `marlin contract check`.

## Consequences
- Apps with gRPC run on Helidon. The JDK engine stays HTTP/1.1 only, as ADR 0013 planned.
- Builds run `protoc`. The Gradle plugin downloads it once per version, like the Gradle
  distribution.
- Generated protobuf messages are mutable builders, not records. Services convert between them
  and the app's records at the edge, as HTTP handlers do with DTOs.
- Adding the HTTP/2 module lets ordinary routes be reached over cleartext HTTP/2 as well.
  `tests/engines` gains an HTTP/2 run of the contract suite, so the routes behave the same.
- Not now: gRPC-Web and JSON transcoding (both belong to a gateway), protovalidate rules, TLS on
  the engines (its own step), automatic retries and hedging, Java-first messages, and gRPC on the
  JDK engine.

## As built (G1)
- **Versions.** grpc-java 1.73.0, protobuf-java and `protoc` 4.36.0, and the protobuf Gradle
  plugin 0.10.1, in the version catalog. grpc-java's plugin runs with `@generated=omit`, because
  Java 25 has no `javax.annotation.Generated`. Guava is pinned to 33.5.0-jre: the 33.3 that
  grpc-java brings uses `sun.misc.Unsafe`, and Java 25 warns about it on every run.
- **Core.** Core gained a `Protocol` SPI, passed to the engine in `ServerOptions.protocols`, and
  `MarlinApp.call(exchange, work)`, which runs work in the request scope with the audit, metrics
  and query log an HTTP request gets. marlin-server-helidon has `HelidonProtocol`, which adds its
  routing to the server's config. The JDK engine refuses any protocol, naming the fix.
- **Wiring is in the module's `_Wiring`,** not a `Greeter_Grpc` class: one
  `GrpcServices.of(container).service(GreeterGrpc.SERVICE_NAME, ...)` call per service, with one
  `GrpcCalls.unary(...)` (or `serverStreaming`, `clientStreaming`, `bidiStreaming`) per rpc. Each
  takes the descriptor, the access middleware (null for `@Public`) and a lambda that calls the
  method. `GrpcFeature` turns the registry into Helidon's `GrpcRouting`.
- **Calls** use grpc-java's `ServerCall` API directly. Each call runs on a virtual thread of its
  own, inside `MarlinApp.call`. Unary calls read one message; streaming ones ask for the next
  message as the method reads. The deadline comes from the `grpc-timeout` header.
- **A service no module lists gets a warning,** as a controller does, not an error.
- **More build checks:** two public methods with one name, a class that's both a `@Controller`
  and a `@GrpcService`, a `@Permission` rule on an rpc that streams its requests (there is no one
  message to read), and `@Idempotent`, `@RateLimit`, `@UseGuards`, `@UseInterceptors` or
  `@QueryBudget`, which are HTTP-only.
- **`GrpcContext.caller()`** is empty on `@Public` rpcs, which don't authenticate.
- **Errors.** Every 409 maps to `ABORTED`; a unique-key 409 isn't told apart as
  `ALREADY_EXISTS` yet (done in G3). An unknown method was noted here as answering `NOT_FOUND`;
  G3 found that came from Helidon's client, and the server answers `UNIMPLEMENTED`.
- **No size limit yet.** `marlin.grpc.max-message-size` isn't read in G1 (done in G3).
- **Tests** use `app.grpc(GreeterGrpc::newBlockingStub)` and `app.grpcAs(user, ...)`, not
  `.as(user)`. The channel uses grpc-java's OkHttp transport: Helidon's gRPC client drops the
  status description and the trailers, so tests couldn't see error messages. G2's clients will
  use the same transport.
- **`tests/engines` has no HTTP/2 run yet.** Routes over HTTP/2 are Helidon's own module; the
  contract suite still runs over HTTP/1.1.
- **CLI.** `marlin routes` lists rpcs as `GRPC` rows, and `marlin security lock` records them as
  `GRPC <service>/<rpc>`. `marlin add grpc` doesn't edit the engine line: marlin-grpc brings the
  Helidon engine, which outranks the JDK one, and the command says to remove `marlin-server-jdk`.
  `marlin g grpc greeter` names the class `GreeterGrpcService`, so it doesn't clash with
  `GreeterGrpc` or a `GreeterService`. The `.proto` package is `<base package>.<name>` whatever
  the layout, so moving Java folders doesn't rename the service on the wire; messages go in
  `<base package>.<name>.proto`.

## As built (G2)
- **Settings** are under `marlin.grpc.clients.<name>`: `url`, `urls` or `service`, `deadline`
  (10s), `token`, `oauth2.*` and `headers.<key>`. They're apart from `marlin.clients`, so an HTTP
  client and a gRPC client may share a name. marlin-grpc depends on marlin-client, whose
  `Instances` (now public) finds and spreads over the instances, and whose `OAuth2Tokens` reads
  the `oauth2` settings under any prefix.
- **`GrpcChannel`** is an `io.grpc.Channel` with one grpc-java OkHttp channel per instance, not
  Helidon's client (see G1). It picks an instance per call, skips one that answers
  `UNAVAILABLE`, adds the token and headers, and records `grpc.client.calls` and
  `grpc.client.duration`. A call answered `UNAUTHENTICATED` drops the cached OAuth2 token; the call
  itself isn't repeated. Channels aren't closed at shutdown: the container closes no providers,
  and grpc-java's threads are daemons.
- **Deadlines carry on** through `GrpcContext.current()`, a scoped value bound while a
  `@GrpcService` method runs, which apps can read too.
- **Wiring.** The processor passes `GrpcChannel.fromConfig(app, "<name>")` for the `GrpcChannel`
  parameter of a `@GrpcClient` `@Provides` method. New build checks: `@GrpcClient` off a
  `@Provides` method, a name that can't be a setting, no `GrpcChannel` parameter or two, and a
  `GrpcChannel` without `@GrpcClient`. The metadata's `grpc.clients` records each client's name,
  the service its stub calls (the `SERVICE_NAME` of the class the stub is nested in), the stub
  and the provider.
- **`StubGrpc`** is in marlin-testing (with grpc and Helidon's gRPC server as compile-only
  dependencies, as for `TestApp.grpc`). It serves `BindableService`s and records each call's
  method and metadata.
- **CLI.** `marlin g grpc-client <name> --proto <file>` copies the file to
  `src/main/proto/<proto package>/`, never over a different one, and notes imports to copy too. It
  writes `<Name>GrpcClientModule` exporting the blocking stub, imported by the nearest module, the
  settings and `<NAME>_GRPC_URL` in `.env.example`, and a `StubGrpc` test when the service has a
  unary rpc on its own file's messages. `cli/src/proto.rs` reads the `.proto` file; G3's contract
  check will build on it. `marlin services` marks gRPC clients "over gRPC", and `marlin explain`
  lists a module's rpcs and gRPC clients. `marlin g grpc` and `g grpc-client` run
  `marlin add grpc` when it's missing.

## As built (G3)
- **Health.** `grpc.health.v1.Health` is served beside the app's services. `Check` answers from
  `MarlinApp.health()`, the report behind `/health/ready`: `SERVING`, or `NOT_SERVING` when a
  check fails or shutdown has begun. The empty name stands for the app, each served service's full
  name for itself, and other names get `NOT_FOUND`. `Watch` sends the status, then sends it again
  when it changes, checking every five seconds.
- **Reflection** is Helidon's `GrpcReflectionFeature`, on when `marlin.grpc.reflection` is true,
  which by default means in `dev`. Helidon's reflection needs each route's `.proto` file
  descriptor, so services are registered with the one the generated `getServiceDescriptor()`
  carries. The wiring passes the `ServiceDescriptor` now, not the `SERVICE_NAME`. Helidon's
  `list` names a service once per method, so `grpc.health.v1.Health` shows twice in `grpcurl list`.
- **Message size.** Helidon has no per-message limit: `GrpcConfig.maxReadBufferSize` only decides
  when a large read buffer is replaced. A message that fails to parse is logged and the call
  dropped without a status. So marlin-grpc checks each request's serialized size as it arrives,
  against `marlin.grpc.max-message-size` (4MB), and ends the call with `RESOURCE_EXHAUSTED`,
  naming the setting. Helidon has read the message by then, so this protects handlers, not memory.
- **Streamed requests** are all asked for at once. Helidon queues what the client sends without
  bound anyway, and calls `onHalfClose` after handing over only the messages asked for. Asking for
  one at a time lost the messages still queued when the client finished, which showed up as a
  flaky client-streaming test. Replies still wait while the client isn't ready.
- **`ALREADY_EXISTS`.** marlin-data's repositories keep the database error as the cause of the
  409 they throw for SQLSTATE 23505. `GrpcErrors` looks for that state in the causes, of a 409 or
  of an untranslated error, and answers `ALREADY_EXISTS`. Other 409s stay `ABORTED`.
- **Dev UI.** marlin-grpc answers `/_marlin/api/grpc` in dev with each rpc's full method name,
  kind, handler and access. The Routes section adds a `gRPC` row per rpc after the HTTP routes,
  naming how it streams.
- **Kubernetes.** `marlin add kubernetes` adds `appProtocol: kubernetes.io/h2c` to the Service
  port when build.gradle.kts has marlin-grpc. `marlin add grpc` says to rerun it when
  `k8s/base/service.yaml` exists.
- **Contract check.** `cli/src/proto.rs` also reads message fields (number, name, type, with
  `repeated` and `map<K, V>`, through `oneof`s and nested messages) and `reserved` numbers and
  names. `marlin contract check` reads every project's `src/main/proto`. It compares a pair when
  one side's metadata has a `@GrpcClient` for a service the other side's metadata serves. The
  projects compared are those in marlin.yml, and siblings in the services folder whose files
  define a service this project's files also define. Types are compared relative to each file's
  package. Fields match by number, then by name to report a moved number. A renamed field is
  fine; a removed one is a warning unless the server reserves its number or name. Messages are
  compared when both copies define them in the file that has the service. The JSON output gains
  `grpc` reports.
