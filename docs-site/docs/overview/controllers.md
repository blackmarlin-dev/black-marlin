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

### Choosing the status as the route runs

When the status depends on what happened, such as 200 when an import finished and 202 when it was
queued, return `Response<T>` and list the statuses on `@Status`, default first:

```java
@Post("/imports")
@Status({200, 202})
public Response<ImportResult> importUsers(@Body ImportRequest request) {
    if (request.users().size() <= 100) {
        return Response.ok(imports.now(request.users()));
    }
    return Response.accepted(imports.later(request.users()));
}
```

`T` is the body's type, so OpenAPI and the [TypeScript client](../apis/typescript-client.md)
describe it for each listed status. In the client, `.result()` gives the call's `status`.

| Factory | Status |
| --- | --- |
| `Response.ok(body)` | 200 |
| `Response.created(body, location)` | 201, with `Location` |
| `Response.accepted(body)` | 202 |
| `Response.noContent()` | 204, as `Response<Void>` |
| `Response.redirect(location)`, `Response.seeOther(location)` | 302, 303 |
| `Response.status(code, body)` | any |

Each wither returns a new response: `.header(name, value)`, `.location(uri)`, `.eTag(tag)`,
`.cacheControl(value)` and `.cookie(cookie)`.

```java
return Response.ok(report).eTag("v" + report.version()).cacheControl("max-age=60");
```

Errors aren't listed: throw them, as `HttpStatusException` or an exception with `@ErrorStatus`,
so the client gets the app's [problem response](errors.md). In the `dev` and `test` profiles, a
status the route doesn't list is logged once, with the `@Status` to add:

```text
WARN  marlin.http  POST /users/imports answered 202, which UsersController.importUsers's
  @Status doesn't list (it lists 200), so OpenAPI and the TypeScript client don't know
  about it. Add @Status({200, 202}) to UsersController.importUsers.
```

`Response<T>` also works as `Promise<Response<T>>`, and `ctx.respond(response)` sends one from
any handler, such as an [Express-style](../fundamentals/styles.md) route.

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

A body can also be a list or a map of records, for a route that takes many at once:

```java
@Post("/bulk")
@Status(201)
public List<User> createAll(@Body List<NewUser> users) {
    return users.stream().map(this.users::create).toList();
}
```

The item type reaches the JSON reader, so each item arrives as a `NewUser`, and OpenAPI and the
TypeScript client describe the body as an array of them. The items of a generic body aren't
validated yet: when `NewUser` has constraints, the build fails and says to wrap the list in a
record, such as `record NewUsers(List<NewUser> items)`, whose items are checked.

## Telling clients what a change refreshes

The TypeScript client's [query cache](../apis/query-cache.md#what-refreshes-after-a-change)
refreshes the GET routes under a path after a change under it. Where paths don't say it, tag the
routes: `@Changes("stock")` on the route that changes data, `@Reads("stock")` on the routes that
show it. On a controller, `@Reads` covers its GET routes and `@Changes` the others.

## Using `Context` directly

When you need full control over the HTTP exchange—reading cookies, setting response headers, streaming bytes, or redirecting—add `Context ctx` as a method parameter:

```java
@Get("/export")
public void export(Context ctx) {
    ctx.header("Content-Disposition", "attachment; filename=\"users.csv\"");
    ctx.header("Content-Type", "text/csv; charset=utf-8");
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

## Testing

`@MarlinTest` starts the app once for the test class, on a free port with the `test` profile.
`TestClient` calls the real routes, so a test goes through the access check, binding and
validation, as a request from a browser would. This test is from the
[First steps](../introduction/first-steps/create-the-app.md) app:

```java
package com.example.shelf.hello.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class HelloControllerTest {

    @Test
    void greets(TestClient client) {
        var response = client.get("/hello?name=Marlin");
        assertEquals(200, response.status());
        assertEquals("Hello, Marlin!",
            response.json(HelloController.Greeting.class).message());
    }

    @Test
    void greetsByName(TestClient client) {
        var response = client.get("/hello/Ada");
        assertEquals(200, response.status());
        assertEquals("Hello, Ada!",
            response.json(HelloController.Greeting.class).message());
    }
}
```

`marlin g test c UsersController` writes tests like these for every route of a controller: a
success test, a 400 test for each constraint, and 401 and 403 tests.
See [Testing](testing.md) for signed-in callers, fakes and databases.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `@RestController` with `@RequestMapping("/users")` | `@Controller('users')` | `@Controller("/users")` |
| `@GetMapping("/{id}")`, `@PostMapping` | `@Get(':id')`, `@Post()` | `@Get("/{id}")`, `@Post` |
| `@PathVariable` | `@Param('id')` | `@Param` |
| `@RequestParam` | `@Query('limit')` | `@Query("limit")` |
| `@RequestHeader` | `@Headers('x-request-id')` | `@Header("X-Request-Id")` |
| `@RequestBody @Valid` | `@Body()` with `ValidationPipe` | `@Body`: constraints are always checked |
| `@ResponseStatus(HttpStatus.CREATED)` | `@HttpCode(201)` | `@Status(201)` |
| `ResponseEntity<T>` | `@HttpCode` with `@Res({ passthrough: true })` | `Response<T>` |
| `HttpServletRequest` | `@Req()`, `@Res()` | `Context` |
| Found by component scanning | Listed in a module's `controllers` | Listed in a module's `controllers` |

The difference from both: a route that doesn't say who may call it doesn't compile.

## When it fails

These are checked while the code compiles, so they stop `marlin dev` and `marlin build` with the
file and line.

**A route has no access rule.** Routes are denied by default:

```text
HelloController.java:18: error: GET /hello (HelloController.hello) doesn't say who may
  call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or
  @Permission(...) to the method or to HelloController, or @Authenticated to the root
  module to make signed-in callers the app's default.
```

**`@Param` names a placeholder the path doesn't have.** The message lists the ones it has:

```text
HelloController.java:24: error: @Param("nme") doesn't match the path /hello/{name}. Path
  parameters: [name]. Rename the parameter or the placeholder so they match.
```

**A parameter has no binding annotation:**

```text
HelloController.java:24: error: Parameter name of helloTo needs @Param, @Query, @Header,
  @Body or @Form, a parameter annotation such as @CurrentUser, or must be a Context.
```

**A list or map body holds a record with constraints.** Wrap it in a record:

```text
error: @Body List<NewOrder> holds NewOrder, which has constraints, and the items of a
  generic body aren't validated yet. Wrap them in a record, for example
  `record Orders(List<NewOrder> items)`.
```

**A route method is private or static:**

```text
HelloController.java:24: error: Route method helloTo must be public and not static. Make
  it a public instance method.
```

**A method has two HTTP method annotations**, such as `@Get` and `@Post`:

```text
HelloController.java:26: error: helloTo has more than one HTTP method annotation. Keep
  one, and add a second method for the other HTTP method.
```

**A `Response` has no body type.** Write the body's type, or `Void`:

```text
UsersController.java:31: error: UsersController.importUsers returns Response without a
  body type, so OpenAPI and the TypeScript client can't describe it. Write the body's
  type, such as Response<Bookmark>, or Response<Void> when there's no body.
```

**`@Status` lists an error** on a route returning `Response<T>`. A warning: throw it instead.

```text
UsersController.java:30: warning: @Status on UsersController.find lists 404, an error.
  Throw it instead, as new HttpStatusException(404, "...") or an exception with
  @ErrorStatus, so the client gets the app's problem+json; list only the statuses of a
  success.
```

**A controller isn't in any module.** This one is a warning, since the code is valid, but its
routes aren't served until a module lists it:

```text
PingController.java:9: warning: PingController is a @Controller but no @Module lists it in
  controllers, so its routes won't be served.
```

## Related pages

- [Providers](providers.md): the services a controller receives in its constructor
- [Modules](modules.md): where controllers are listed
- [Validation & parameter binding](validation-and-binding.md): constraints and `@ParamSource`
- [Guards](guards.md) and [access rules](../security/access-rules.md): who may call a route
- [Exception handling](errors.md): the problem responses routes answer with
- [TypeScript client](../apis/typescript-client.md): typed calls to these routes from a frontend
