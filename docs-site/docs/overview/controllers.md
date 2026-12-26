---
title: Controllers
---

# Controllers

Controllers are responsible for handling incoming **requests** and returning **responses** to the client.

```mermaid
flowchart LR
  C["Client HTTP Request"] --> R["Router"]
  R --> Ctrl["UsersController"]
  Ctrl --> S["UsersService"]
  S --> Ctrl
  Ctrl --> Res["JSON / Status / View Response"]
```

A controller's purpose is to receive specific requests for the application. Routing determines which controller receives which request. Frequently, each controller has more than one route, and different routes can perform different actions.

In Black Marlin, you create a controller by annotating a class with `@Controller` and listing it in a module's `controllers`.

## Routing

In the following example, we use `@Controller("/users")` to group a set of related routes under the `/users` path prefix:

```java
package com.example.users;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import java.util.List;

@Controller("/users")
@Public
public class UsersController {

    private final UsersService users;

    public UsersController(UsersService users) {
        this.users = users;
    }

    @Get
    public List<User> findAll() {
        return users.findAll();
    }
}
```

:::tip Access is denied by default
Every route—or its controller—must declare who may call it (`@Public`, `@Authenticated`, `@Roles`, `@Permission`, etc.). A route with no access annotation fails the build. See [Guards](guards.md) and [Security & access](../security/overview.md).
:::

You can generate a controller quickly with the CLI:

```bash
marlin g co users
```

The `@Get` annotation before `findAll()` tells Black Marlin to create a handler for `GET /users`. If you pass a path to `@Get`, such as `@Get("/active")`, the route maps to `GET /users/active`.

The examples below are methods of controllers like this one. The service each calls (`users`,
`orders`, `profiles`) is a field its controller receives in its constructor, as `UsersController`
receives `UsersService`.

### HTTP method annotations

Black Marlin provides annotations for all standard HTTP methods:

| Annotation | HTTP Method | Example |
| --- | --- | --- |
| `@Get` / `@Get("/{id}")` | `GET` | Read a resource or list |
| `@Post` / `@Post("/bulk")` | `POST` | Create a resource or trigger an action |
| `@Put("/{id}")` | `PUT` | Replace a resource |
| `@Patch("/{id}")` | `PATCH` | Partially update a resource |
| `@Delete("/{id}")` | `DELETE` | Delete a resource |

### Status codes

By default, a route that returns a value responds with **200 OK**, and a `void` route responds with **204 No Content**. You can change the default status code at the method level with `@Status`:

```java
@Post
@Status(201)
public User create(@Body CreateUserRequest request) {
    return users.create(request);
}
```

For dynamic status codes (for example, returning 200 vs 202 depending on a condition), inject `Context` and call `ctx.status(202)`.

## Request parameters

Controller methods can declare parameters using binding annotations. Black Marlin's annotation processor generates direct extraction and type conversion code at compile time—no reflection is used.

| Annotation | Source | Supported Types & Behavior |
| --- | --- | --- |
| `@Param` | URL path segment | `String`, `UUID`, `int`/`Integer`, `long`/`Long`, `double`/`Double`, `boolean`/`Boolean`, enums. Invalid format returns `400 Bad Request`. |
| `@Query` | URL query string | Same types as `@Param`. Absent value is `null` for reference types, or `400` for primitives (`int`, `long`, etc.). |
| `@Header` | HTTP request header | Case-insensitive header name. Absent value is `null` (or `400` for primitives). |
| `@Body` | JSON request body | Deserialized with Jackson and validated if constrained. Missing/malformed JSON returns `400`; non-JSON `Content-Type` returns `415`. |
| `@Form` | Form / multipart body | Binds URL-encoded forms and file uploads (`Upload`). See [Files & uploads](../techniques/files.md). |
| `@CurrentUser` | Authenticated caller | Binds `Principal` (or custom type via `@ParamSource`). |
| `Context` | Full request/response | Gives direct access to headers, cookies, streams, client IP, and response helpers. |

### Route parameters (`@Param`)

Routes with dynamic segments use `{name}` syntax:

```java
@Get("/{id}")
public User findOne(@Param UUID id) {
    return users.findById(id);
}
```

By default, `@Param` matches the Java parameter name (`id`). If the parameter name differs from the path placeholder, specify it explicitly:

```java
@Get("/{userId}/orders/{orderId}")
public Order findOrder(@Param("userId") UUID uid, @Param("orderId") UUID oid) {
    return orders.find(uid, oid);
}
```

If `@Param("uid")` does not match any `{...}` segment in the route path, compilation fails with the exact list of available path parameters.

### Query parameters (`@Query`)

```java
@Get
public List<Order> list(
        @Query("status") OrderStatus status,
        @Query("limit") @Min(1) @Max(100) Integer limit) {
    int pageSize = limit != null ? limit : 20;
    return orders.find(status, pageSize);
}
```

Use boxed types (`Integer`, `Long`, `Boolean`) for optional query parameters so absent values bind as `null`. Primitive types (`int`, `long`, `boolean`) are treated as required and return `400 Bad Request` when omitted.

### Headers (`@Header`)

```java
@Get("/me")
public Profile me(@Header("X-Request-Id") String requestId) {
    return profiles.current(requestId);
}
```

### Request payloads (`@Body`)

Use Java `record` types for DTOs. Combine `@Body` with validation constraints from `dev.blackmarlin.validation.*` to validate payloads automatically before your handler executes:

```java
public record CreateUserRequest(
    @NotBlank @Size(max = 80) String name,
    @NotNull @Email String email) {}

@Post
@Status(201)
public User create(@Body CreateUserRequest request) {
    return users.create(request);
}
```

See [Validation & parameter binding](validation-and-binding.md) for the full list of validation constraints.

## Telling clients what a change refreshes

The TypeScript client's [query cache](../apis/typescript-client.md#what-refreshes-after-a-change)
refreshes the GET routes under a path after a change under it. Where paths don't say it, tag the
routes: `@Changes("stock")` on the route that changes data, `@Reads("stock")` on the routes that
show it. On a controller, `@Reads` covers its GET routes and `@Changes` the others.

## Using `Context` directly

When you need full control over the HTTP exchange—reading cookies, setting response headers, streaming bytes, or redirecting—add `Context ctx` as a method parameter:

```java
@Get("/export")
public void export(Context ctx) {
    ctx.header("Content-Disposition", "attachment; filename=\"users.csv\"");
    ctx.contentType("text/csv");
    ctx.send("id,email\n1,ada@example.com\n");
}
```

You can also access the current request's `Context` anywhere on the request thread (including inside `async(...)` tasks) via `Context.current()`, which is backed by a Java `ScopedValue`.

### Cookies

`Cookie.of(name, value)` starts with secure defaults (`HttpOnly`, `Secure`, `SameSite=Lax`, `Path=/`, session-scoped):

```java
@Post("/preferences")
@Authenticated
public void savePreferences(@Body Preferences prefs, Context ctx) {
    ctx.cookie(
        Cookie.of("theme", prefs.theme())
            .httpOnly(false)
            .maxAge(Duration.ofDays(365))
    );
}

// Reading a cookie
String theme = ctx.cookie("theme").orElse("light");

// Deleting a cookie
ctx.cookie(Cookie.expired("theme"));
```

Cookie values must be cookie-safe ASCII. `SameSite.NONE` requires `Secure`, and `__Host-` cookie names require `Secure`, `Path=/`, and no domain; invalid configurations fail immediately with a clear fix rather than being silently dropped by browsers.

## Async and parallel work

Every incoming request runs on its own **virtual thread**, so plain blocking I/O (JDBC queries, HTTP client calls) is already non-blocking at the OS thread level. You do not need `Promise` or `CompletableFuture` for sequential code.

When a single endpoint needs to run several independent operations concurrently, use `async` and `await` from `dev.blackmarlin.core.async.Async`:

```java
import static dev.blackmarlin.core.async.Async.*;

@Get("/{id}/profile")
public Profile profile(@Param UUID id) {
    Promise<User> user = async(() -> users.find(id));
    Promise<List<Order>> recent = async(() -> orders.forUser(id));
    return new Profile(await(user), await(recent));
}
```

- A route method can also return `Promise<T>` or `CompletableFuture<T>` directly; the generated wiring awaits it and serializes the resolved value.
- `Context.current()` is propagated into `async(...)` tasks.
- `await(promise)` rethrows unchecked exceptions as-is (so `HttpStatusException` still produces the expected HTTP status).
- `await(promise, Duration.ofSeconds(2))` throws `AsyncTimeoutException` if the work exceeds the deadline.
- `Promise` supports `Promise.all`, `Promise.race`, `Promise.resolve`, `Promise.reject`, `then`, `recover`, `whenDone`, and `timeout(Duration)`.

## Full CRUD example

```java
package com.example.users;

import dev.blackmarlin.annotations.*;
import java.util.List;
import java.util.UUID;

@Controller("/users")
@Authenticated
public class UsersController {

    private final UsersService users;

    public UsersController(UsersService users) {
        this.users = users;
    }

    @Get
    @Public
    public List<User> findAll(@Query("email") String email) {
        return users.findAll(email);
    }

    @Get("/{id}")
    @Public
    public User findOne(@Param UUID id) {
        return users.findById(id);
    }

    @Post
    @Status(201)
    @Roles("ADMIN")
    public User create(@Body CreateUserRequest request) {
        return users.create(request);
    }

    @Put("/{id}")
    @Roles("ADMIN")
    public User update(@Param UUID id, @Body UpdateUserRequest request) {
        return users.update(id, request);
    }

    @Delete("/{id}")
    @Roles("ADMIN")
    public void remove(@Param UUID id) {
        users.delete(id);
    }
}
```

Remember to register `UsersController` in its module's `controllers` array so `marlin-processor` generates its route wiring and registers it in OpenAPI (`/docs`) and `marlin routes`.
