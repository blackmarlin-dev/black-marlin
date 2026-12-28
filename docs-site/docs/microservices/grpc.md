---
title: gRPC services
---

# gRPC services

marlin-grpc serves gRPC services written from `.proto` files, and calls other teams' gRPC
services. Here are the parts:

- **The `.proto` file** is the contract. `protoc` turns it into Java when the app builds, and
  other teams generate their clients from the same file, in any language.
- **A `@GrpcService` class** has one plain method per rpc. The build checks every method against
  the `.proto` file, so a missing rpc or a wrong signature fails the build, not a call.
- **Access is the same as for routes.** An rpc is denied until it's marked `@Public`,
  `@Authenticated`, `@Roles` or `@Permission`.
- **A `@GrpcClient` provider** makes a stub for another service, found by name as
  [HTTP clients](../techniques/http-client.md) are, with deadlines and tokens handled for you.

gRPC is served on the app's port, next to the HTTP routes, by the Helidon engine. Use it when
another team, or a client in another language, wants a typed contract and streaming. For
browsers and most public APIs, HTTP routes with [OpenAPI](../apis/openapi.md) are simpler.

## Quick start

```bash
marlin add grpc
marlin g grpc greeter
marlin dev
grpcurl -plaintext -d '{"name": "Ada"}' \
    localhost:6275 com.acme.shop.greeter.Greeter/Hello
```

`marlin add grpc` adds marlin-grpc and the protobuf Gradle plugin, with `protoc` and grpc-java's
code generator set up. `.proto` files go in `src/main/proto`. `marlin g grpc` and
`marlin g grpc-client` run it for you when the app doesn't have it yet. The generated service
has one rpc, `Hello`, and the call above answers `{"message": "Hello, Ada"}`.

`marlin g grpc greeter` writes three files and lists the service in the nearest module's
`controllers`:

- `src/main/proto/<base package>/greeter/greeter.proto`, whose package names the service on the
  wire (`com.acme.shop.greeter.Greeter`) whatever folders the Java classes are in;
- `GreeterGrpcService`, which serves it;
- a test that calls it.

## The `.proto` file

```protobuf
syntax = "proto3";

package com.acme.shop.greeter;

option java_package = "com.acme.shop.greeter.proto";
option java_multiple_files = true;

service Greeter {
  rpc SayHello (HelloRequest) returns (HelloReply);
  rpc ListGreetings (HelloRequest) returns (stream HelloReply);
  rpc Record (stream HelloRequest) returns (Summary);
  rpc Chat (stream HelloRequest) returns (stream HelloReply);
}

message HelloRequest {
  string name = 1;
  int32 count = 2;
}

message HelloReply {
  string message = 1;
}

message Summary {
  int32 count = 1;
}
```

When the app builds, `protoc` writes the message classes (`HelloRequest`, `HelloReply`) and
`GreeterGrpc`, which describes each rpc. These are the standard grpc-java classes, so any gRPC
Java library can use them.

## Services

A service is a class with `@GrpcService`, naming the class `protoc` generated:

```java
@Public
@GrpcService(GreeterGrpc.class)
public class Greeter {

    private final Greetings greetings;

    public Greeter(Greetings greetings) {
        this.greetings = greetings;
    }

    public HelloReply sayHello(HelloRequest request) {
        String message = greetings.greet(request.getName());
        return HelloReply.newBuilder().setMessage(message).build();
    }

    public void listGreetings(HelloRequest request, Replies<HelloReply> replies) {
        for (int i = 1; i <= request.getCount(); i++) {
            replies.send(HelloReply.newBuilder().setMessage("Hello #" + i).build());
        }
    }

    public Summary record(Requests<HelloRequest> requests) {
        int count = 0;
        for (HelloRequest request : requests) {
            count++;
        }
        return Summary.newBuilder().setCount(count).build();
    }

    public void chat(Requests<HelloRequest> requests, Replies<HelloReply> replies) {
        for (HelloRequest request : requests) {
            String message = "Hello, " + request.getName();
            replies.send(HelloReply.newBuilder().setMessage(message).build());
        }
    }
}
```

List it in a module's `controllers`, like a controller. It gets its dependencies through the
constructor, like any provider.

Each rpc is a public method named like the rpc in lower camel case: `SayHello` is `sayHello`.
Its shape follows the rpc's kind:

| rpc | Method |
| --- | --- |
| `rpc A (Req) returns (Res)` | `Res a(Req request)` |
| `rpc A (Req) returns (stream Res)` | `void a(Req request, Replies<Res> replies)` |
| `rpc A (stream Req) returns (Res)` | `Res a(Requests<Req> requests)` |
| `rpc A (stream Req) returns (stream Res)` | `void a(Requests<Req> requests, Replies<Res> replies)` |

- **Methods are plain blocking code.** Each call runs on its own virtual thread, so a method can
  call the database or another service directly.
- **`Requests` is read in a for loop.** Each step waits for the client's next message. The loop
  ends when the client finishes sending.
- **`Replies.send` waits while the client is slow to read,** so a loop that sends many replies
  doesn't fill memory. The stream ends when the method returns.
- **Any method can take a `GrpcContext` last.** It has the full method name, the call's metadata
  (`context.header("x-request-id")`), the deadline, and the signed-in caller.

The build checks every method against the `.proto` file: see [When it fails](#when-it-fails).

## Who may call

The access annotations work as they do on routes, on the class or on each method. An rpc
without one fails the build.

```java
@Authenticated
@GrpcService(OrdersGrpc.class)
public class Orders {

    public OrderReply get(GetOrder request) { ... }

    @Roles("ADMIN")
    public OrderReply cancel(CancelOrder request) { ... }

    @Permission(rule = OwnOrder.class)
    public OrderReply update(UpdateOrder request) { ... }
}
```

- Callers sign in as they do over HTTP: the `authorization` metadata carries the bearer token,
  and the app's authenticator reads it.
- Calls carry the caller's [trace](../techniques/tracing.md) in `traceparent` metadata, and the
  service continues it, as a route does.
- A `@Permission` rule reads the request message, so a rule implements `Rule<UpdateOrder>`. An rpc
  that streams its requests has no single message to read, so a rule on one fails the build.
  Check the caller inside the method instead, through `GrpcContext.caller()`.
- `marlin security lock` records rpcs next to routes, keyed `GRPC shop.Orders/Cancel`, and
  `marlin security diff` fails when one becomes more open.

## Guards and interceptors

`@UseGuards`, `@UseInterceptors`, `@RateLimit` and `@QueryBudget` work on a `@GrpcService` class
or rpc method as they do on routes. They use the same `Guard` and `Interceptor` classes, which are
providers of the module.

```java
@Authenticated
@UseInterceptors(TimingInterceptor.class)
@GrpcService(OrdersGrpc.class)
public class Orders {

    @UseGuards(OpenHoursGuard.class)
    @RateLimit(requests = 10, per = "PT1M")
    public OrderReply place(PlaceOrder request) { ... }
}
```

- The access check runs first, then the guards, then the interceptors around the method. A guard
  that returns false ends the call with `PERMISSION_DENIED`. One that throws
  `HttpStatusException(401)` ends it with `UNAUTHENTICATED`.
- `invocation.proceed()` returns the reply of a unary or client-streaming rpc, and an
  interceptor can return another reply of the same type instead (another type fails the call
  with `INTERNAL`). For an rpc that streams its replies, it runs around the whole call and
  `proceed()` returns null.
- `invocation.type()` is `GRPC`, `invocation.details(GrpcContext.class)` gives the method,
  metadata and deadline, and `invocation.payload()` is the request message, when there's one.
  `invocation.route()` is for HTTP only.
- `@RateLimit` counts per rpc and answers `RESOURCE_EXHAUSTED`. `@QueryBudget` over its budget
  fails with `INTERNAL` in the `test` profile, as a route fails with 500.
- The order is the rate limit, then the app's gRPC interceptors, then the budget, then the
  class's and the method's interceptors.

Interceptors added with `app.useInterceptor(...)` run on routes only, so existing ones don't start
running on rpcs. To run one on rpcs too, name the kinds of call:

```java
app.useInterceptor(new TimingInterceptor(), Invocation.Type.HTTP, Invocation.Type.GRPC);
```

`@Idempotent` is for HTTP routes and fails the build on a gRPC service. For a retry-safe rpc,
take an idempotency key in the request message and check it in the method.

The Dev UI's Routes section lists each rpc's guards and interceptors under its handler.

## Errors

A call ends with a gRPC status. Throw `GrpcException` for any status:

```java
throw new GrpcException(Status.Code.ALREADY_EXISTS,
    "An order with that reference exists.");
```

Your own exceptions with `@ErrorStatus` or an `ErrorMapper` map from the status they give, with
their title, type and extra members as a `google.rpc.ErrorInfo` detail. See
[Your own exceptions](../overview/errors.md#your-own-exceptions).

Marlin's other exceptions map from their HTTP status:

| Exception or HTTP status | gRPC status |
| --- | --- |
| `ValidationException`, 400, 422 | `INVALID_ARGUMENT`, with the violations as `google.rpc.BadRequest` details |
| 401 | `UNAUTHENTICATED` |
| 403 | `PERMISSION_DENIED` |
| 404 | `NOT_FOUND` |
| 409 for a unique key that's taken (marlin-data's repositories, or SQLSTATE 23505 from JDBC) | `ALREADY_EXISTS` |
| other 409 | `ABORTED` |
| 412, other 4xx | `FAILED_PRECONDITION` |
| 429 | `RESOURCE_EXHAUSTED` |
| 501 | `UNIMPLEMENTED` |
| 503 | `UNAVAILABLE` |
| 504 | `DEADLINE_EXCEEDED` |
| anything else | `INTERNAL` |

Outside the dev and test profiles, an `INTERNAL` status says "Unexpected error. See the server
log." and the log has the exception.

## Deadlines and cancellation

When the client sets a deadline and it passes, or the client cancels, the method's thread is
interrupted. Blocking calls such as `Thread.sleep`, JDBC queries and HTTP calls then stop, and the
call ends with `DEADLINE_EXCEEDED` or `CANCELLED`. `GrpcContext.deadline()` tells a method how
long it has.

## Calling other services

To call another team's service, get its `.proto` file from them and run:

```bash
marlin g grpc-client billing --proto path/to/billing.proto
```

It copies the file into `src/main/proto` and writes a module with the client, imported by the
nearest module:

```java
@Module(exports = BillingGrpc.BillingBlockingStub.class)
public final class BillingGrpcClientModule {

    @Provides
    @GrpcClient("billing")
    static BillingGrpc.BillingBlockingStub billing(GrpcChannel channel) {
        return BillingGrpc.newBlockingStub(channel);
    }
}
```

It also writes the settings and a test. Inject the stub where you call the service:

```java
public class Checkout {

    private final BillingGrpc.BillingBlockingStub billing;

    public Checkout(BillingGrpc.BillingBlockingStub billing) {
        this.billing = billing;
    }

    public String pay(Order order) {
        var request = ChargeRequest.newBuilder()
            .setCustomerId(order.customerId())
            .build();
        return billing.charge(request).getId();
    }
}
```

The generated wiring passes the `GrpcChannel` for the name in `@GrpcClient`. The method can
return any stub of the generated class (blocking, future or async), and can take other providers
too.

- **Where it calls:** `marlin.grpc.clients.billing.url` for one address, `urls` for instances you
  list, or `service` for a name looked up as for HTTP clients: in
  `marlin.discovery.services.<name>`, through a discovery module such as marlin-consul, or as the
  Kubernetes Service's DNS name (see [Service discovery](service-discovery.md)). Calls spread
  over the instances, and one that answers `UNAVAILABLE` is skipped for 30 seconds. `https` URLs
  use TLS with the JVM's trust store.
- **Deadlines:** a call gives up after `deadline` (10s) unless the stub sets its own
  (`billing.withDeadlineAfter(2, SECONDS)`). A call made while the app handles an rpc gets what's
  left of that rpc's deadline when that's sooner, so a slow service doesn't keep working for a
  caller that has given up.
- **Signing in:** `token` sends a fixed bearer token, and `oauth2.*` fetches tokens with the client
  credentials grant, as for [HTTP clients](../techniques/http-client.md). A call answered
  `UNAUTHENTICATED` drops the cached token, so the next call fetches a new one.
- **No retries:** whether an rpc is safe to repeat is your decision. A failed call throws
  `StatusRuntimeException` with the service's status.

`marlin dev` in a folder of services points `service` names at the other projects, as it does for
HTTP clients.

## Settings

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.grpc.port` | the app's port | A port of its own for gRPC, for clusters that route HTTP and gRPC differently. |
| `marlin.grpc.max-message-size` | `4MB` | The largest request message an rpc takes. A larger one ends the call with `RESOURCE_EXHAUSTED`. |
| `marlin.grpc.reflection` | on in `dev` | The reflection service, which lets `grpcurl` and Postman list and call rpcs without the `.proto` files. |
| `marlin.grpc.clients.<name>.url`, `.urls` or `.service` | | Where a `@GrpcClient("<name>")` calls; set one. |
| `marlin.grpc.clients.<name>.deadline` | `10s` | How long a call may take when the stub sets no deadline. |
| `marlin.grpc.clients.<name>.token` | | A bearer token sent with every call. |
| `marlin.grpc.clients.<name>.oauth2.*` | | `client-id`, `client-secret`, `token-uri` or `issuer-uri`, `scope`, `audience`: tokens from the identity provider. |
| `marlin.grpc.clients.<name>.headers.<key>` | | Metadata sent with every call, such as `headers.x-team: orders`. |

On the app's port, gRPC clients connect with cleartext HTTP/2 (`usePlaintext()` in grpc-java).
TLS ends at the ingress or the service mesh, as for HTTP.

gRPC needs the Helidon engine. marlin-grpc brings it, and the app fails at startup if
`marlin.server.engine: jdk` is set.

The message size limit is checked as each message arrives. Helidon has read the whole message
by then, so it guards your handlers but not the server's memory. To stop very large messages
before they reach the app, set a limit at the ingress or the mesh as well.

## Health and reflection

Every app that serves gRPC also serves the standard `grpc.health.v1.Health` service. It reports
the checks behind `/health/ready`: `SERVING` when they pass, `NOT_SERVING` when one fails or the
app is shutting down. Ask with an empty service name for the whole app, or with a service's full
name, such as `shop.Greeter`. `Watch` sends the status again when it changes. Kubernetes' `grpc`
probes and gRPC load balancers use this service.

In `dev`, the reflection service (`grpc.reflection.v1`) answers with the app's services and their
`.proto` schemas, so `grpcurl -plaintext localhost:6275 list` and the call in the
[Quick start](#quick-start) need no `.proto` file. Reflection stays off in other profiles unless
you set `marlin.grpc.reflection: true`.

## Checking the contract

`marlin contract check` compares each `@GrpcClient`'s copy of a `.proto` file with the copy in the
project that serves the service, matched by full service name. It looks at the projects listed in
`marlin.yml` and at the projects beside this one in a services folder.

```text
orders calls stock over gRPC (acme.stock.v1.Stock): 2 rpcs checked
  error: rpc Reserve: stock doesn't serve it, so calls answer UNIMPLEMENTED. Put it back
    in stock, or remove it from src/main/proto/acme/stock/v1/stock.proto and stop calling
    it.
  warning: message Item: field `colour` (7) is gone from stock's copy, and the number
    isn't reserved there, so a later field could reuse it with another meaning. Add
    `reserved 7;` to Item in src/main/proto/acme/stock/v1/stock.proto.
1 error, 1 warning
```

These are errors:
- an rpc the server no longer has;
- an rpc whose request or response type changed, or which streams differently;
- a field whose number or type changed.

A field the server removed is a warning when its number isn't `reserved`. Renaming a field is
fine, because only the number goes over the wire. Messages are compared when both copies define
them in the same file.

## Testing

`TestApp.grpc` connects a stub to the running test app:

```java
@MarlinTest(AppModule.class)
class GreeterTest {

    @Test
    void saysHello(TestApp app) {
        var stub = app.grpc(GreeterGrpc::newBlockingStub);
        var reply = stub.sayHello(HelloRequest.newBuilder().setName("Ada").build());
        assertEquals("Hello, Ada", reply.getMessage());
    }

    @Test
    void adminsOnly(TestApp app) {
        var admin = TestUser.of("ada").roles("ADMIN");
        var stub = app.grpcAs(admin, GreeterGrpc::newBlockingStub);
        var reply = stub.secret(HelloRequest.getDefaultInstance());
        assertEquals("the secret", reply.getMessage());
    }
}
```

`app.grpcAs(user, ...)` signs the calls in as `user`, without a real token, as
`client().as(user)` does for HTTP. `@WithUser` applies to the HTTP client only.

### Testing calls to other services

`StubGrpc` serves a stand-in for the other service on a free port, as `StubServer` does for HTTP.
Write the stand-in by extending the generated `ImplBase`, then point the client at the stub:

```java
class CheckoutTest {

    static class FakeBilling extends BillingGrpc.BillingImplBase {
        @Override
        public void charge(ChargeRequest request, StreamObserver<ChargeReply> replies) {
            replies.onNext(ChargeReply.newBuilder().setId("ch_1").build());
            replies.onCompleted();
        }
    }

    @Test
    void paysThroughBilling() {
        try (StubGrpc billing = StubGrpc.start(new FakeBilling());
             TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.grpc.clients.billing.url", billing.url()).start()) {
            assertEquals("ch_1", app.get(Checkout.class).pay(new Order("cus_42")));
            assertEquals("acme.billing.v1.Billing/Charge", billing.lastCall().method());
        }
    }
}
```

`billing.calls()` lists every call with its metadata, such as `call.header("authorization")`.

## Seeing it

- `marlin routes` lists each rpc as a `GRPC` row, with its access, handler and messages. The
  rows for the Greeter above read `GRPC  shop.Greeter/SayHello  PUBLIC  Greeter.sayHello
  HelloRequest -> HelloReply` and, for a streaming rpc, `stream HelloRequest -> stream
  HelloReply`.
- The Dev UI's Routes section lists each rpc after the HTTP routes, marked `gRPC`, with how it
  streams and the method that handles it.
- Each call logs a line such as `gRPC shop.Greeter/SayHello OK in 3 ms`.
- Metrics: `grpc.server.calls` (by method and status), `grpc.server.duration` (by method) and
  `grpc.server.messages` (streamed messages, by method). Clients add `grpc.client.calls` (by
  client, method and status) and `grpc.client.duration`.
- `marlin explain <module>` lists the module's rpcs and the services its `@GrpcClient`
  providers call. `marlin services` shows gRPC clients next to HTTP ones, marked "over gRPC".
- `marlin-metadata.json` lists the services and the clients under `grpc`. The OpenAPI document
  covers HTTP routes only.

## Kubernetes

`marlin add kubernetes` sets `appProtocol: kubernetes.io/h2c` on the Service's port when the app
uses marlin-grpc. Ingress controllers and meshes that read it then forward HTTP/2 to the app,
which gRPC needs. Plain HTTP requests keep working on the same port. If you set
`marlin.grpc.port`, add that port to the Deployment and the Service yourself.

## Coming from Spring Boot or NestJS

| Spring Boot (grpc-spring-boot-starter, Spring gRPC) | NestJS | Black Marlin |
| --- | --- | --- |
| `@GrpcService` extending `GreeterImplBase`, replying through a `StreamObserver` | `@GrpcMethod('Greeter', 'SayHello')` on a controller method | `@GrpcService(GreeterGrpc.class)`, with methods that return the reply |
| A separate gRPC port, `grpc.server.port` | A gRPC microservice with `Transport.GRPC` and `protoPath` | The app's own port, next to HTTP routes |
| Spring Security on the gRPC server | Guards on the controller | `@Public`, `@Authenticated`, `@Roles` or `@Permission`, as on routes |
| `@GrpcClient("billing")` on a field | `ClientGrpc.getService('Billing')` | A `@GrpcClient("billing")` provider, injected through the constructor |
| A missing rpc answers `UNIMPLEMENTED` at runtime | A missing method answers `UNIMPLEMENTED` at runtime | A missing method fails the build |

## When it fails

The build checks each `@GrpcService` against its `.proto` file, and each error names the fix:

```text
GreeterGrpcService.java:18: error: GreeterGrpcService doesn't serve rpc
Goodbye of com.example.greet.greeter.Greeter. Add `public HelloReply
goodbye(HelloRequest request)`.

GreeterGrpcService.java:20: error: GreeterGrpcService.hello doesn't fit rpc
Hello, which is unary (one request, one reply). Write it as `public HelloReply
hello(HelloRequest request)`, with an optional GrpcContext last.

GreeterGrpcService.java:23: error: GreeterGrpcService.shout is public but
isn't an rpc of com.example.greet.greeter.Greeter (its rpcs: Hello). Make it
private, or add the rpc to the .proto file.

GreeterGrpcService.java:19: error: rpc com.example.greet.greeter.Greeter/Hello
(GreeterGrpcService.hello) doesn't say who may call it, and routes are denied
by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to
the method or to GreeterGrpcService, or @Authenticated to the root module to
make signed-in callers the app's default.
```

The build also fails when the class named in `@GrpcService` isn't one `protoc` generated, and
when a class is both a `@Controller` and a `@GrpcService`. A `@GrpcService` that no module lists
gets a warning, as an unlisted controller does; calls to it answer `UNIMPLEMENTED`.

At runtime:

- **`UNIMPLEMENTED` from a client:** the server doesn't have that rpc, or the client's copy of the
  `.proto` file has another package. `marlin contract check` compares the two copies.
- **`UNAVAILABLE` from every call:** nothing listens at the client's address, or a proxy in front
  of the app doesn't speak HTTP/2. Ingress controllers need the h2c port of
  [Kubernetes](#kubernetes).

## Related pages

- [Service discovery](service-discovery.md): the names `service:` looks up
- [Kafka](kafka.md): events between services, when the caller doesn't wait for a reply
- [Guards](../overview/guards.md) and [interceptors](../overview/interceptors.md): the same
  classes run on rpcs
- [Errors](../overview/errors.md): the statuses your exceptions map to
- [Kubernetes](../deployment/kubernetes.md): probes and the h2c Service port
