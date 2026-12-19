---
title: gRPC services
---

# gRPC services

marlin-grpc serves gRPC services written from `.proto` files. Here are the parts:

- **The `.proto` file** is the contract. `protoc` turns it into Java when the app builds, and
  other teams generate their clients from the same file, in any language.
- **A `@GrpcService` class** has one plain method per rpc. The build checks every method against
  the `.proto` file, so a missing rpc or a wrong signature fails the build, not a call.
- **Access is the same as for routes.** An rpc is denied until it's marked `@Public`,
  `@Authenticated`, `@Roles` or `@Permission`.

gRPC is served on the app's port, next to the HTTP routes, by the Helidon engine.

```bash
marlin add grpc
marlin g grpc greeter
```

`marlin add grpc` adds marlin-grpc and the protobuf Gradle plugin, with `protoc` and grpc-java's
code generator set up. `.proto` files go in `src/main/proto`.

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
        return HelloReply.newBuilder().setMessage(greetings.greet(request.getName())).build();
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
            replies.send(HelloReply.newBuilder().setMessage("Hello, " + request.getName()).build());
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

The build fails, naming the fix, when:

- an rpc has no method, and the error gives the signature to write;
- a method has the wrong shape for its rpc;
- a public method isn't an rpc (make it private, or add the rpc to the `.proto` file);
- the class named in `@GrpcService` isn't one `protoc` generated;
- a class is both a `@Controller` and a `@GrpcService`.

A `@GrpcService` that no module lists gets a warning, as an unlisted controller does.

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
- A `@Permission` rule reads the request message, so a rule implements `Rule<UpdateOrder>`. An rpc
  that streams its requests has no single message to read, so a rule on one fails the build.
  Check the caller inside the method instead, through `GrpcContext.caller()`.
- `marlin security lock` records rpcs next to routes, keyed `GRPC shop.Orders/Cancel`, and
  `marlin security diff` fails when one becomes more open.

`@Idempotent`, `@RateLimit`, `@UseGuards`, `@UseInterceptors` and `@QueryBudget` are for HTTP
routes, and fail the build on a gRPC service.

## Errors

A call ends with a gRPC status. Throw `GrpcException` for any status:

```java
throw new GrpcException(Status.Code.ALREADY_EXISTS, "An order with that reference exists.");
```

Marlin's other exceptions map from their HTTP status:

| Exception or HTTP status | gRPC status |
| --- | --- |
| `ValidationException`, 400, 422 | `INVALID_ARGUMENT`, with the violations as `google.rpc.BadRequest` details |
| 401 | `UNAUTHENTICATED` |
| 403 | `PERMISSION_DENIED` |
| 404 | `NOT_FOUND` |
| 409 | `ABORTED` |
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

## Settings

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.grpc.port` | the app's port | A port of its own for gRPC, for clusters that route HTTP and gRPC differently. |

On the app's port, gRPC clients connect with cleartext HTTP/2 (`usePlaintext()` in grpc-java).
TLS ends at the ingress or the service mesh, as for HTTP.

gRPC needs the Helidon engine. marlin-grpc brings it, and the app fails at startup if
`marlin.server.engine: jdk` is set.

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
        var stub = app.grpcAs(TestUser.of("ada").roles("ADMIN"), GreeterGrpc::newBlockingStub);
        assertEquals("the secret", stub.secret(HelloRequest.getDefaultInstance()).getMessage());
    }
}
```

`app.grpcAs(user, ...)` signs the calls in as `user`, without a real token, as
`client().as(user)` does for HTTP. `@WithUser` applies to the HTTP client only.

## Seeing it

- `marlin routes` lists each rpc as a `GRPC` row, with its access, handler and messages:

  ```text
  METHOD  PATH                         ACCESS     HANDLER              GUARDS  BODY
  GET     /orders                      signed in  OrdersController.list
  GRPC    shop.Greeter/SayHello        PUBLIC     Greeter.sayHello             HelloRequest -> HelloReply
  GRPC    shop.Greeter/Chat            PUBLIC     Greeter.chat                 stream HelloRequest -> stream HelloReply
  ```

- Each call logs a line such as `gRPC shop.Greeter/SayHello OK in 3 ms`.
- Metrics: `grpc.server.calls` (by method and status), `grpc.server.duration` (by method) and
  `grpc.server.messages` (streamed messages, by method).
- `marlin-metadata.json` lists the services under `grpc`. The OpenAPI document covers HTTP routes
  only.

Calling other services over gRPC, the health and reflection services, and the Dev UI come next
(see the [roadmap](../roadmap.md)).
