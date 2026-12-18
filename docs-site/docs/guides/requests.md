---
title: Validation, parameters and async
---

# Validation, parameters and async

## Validating requests

Put constraints on the components of a request record. The processor turns them into a plain
`CreateOrderRequest_Validator` class at compile time, with no reflection, and the route checks the
body before your controller runs.

```java
import dev.blackmarlin.validation.*;

public record CreateOrderRequest(
    @NotBlank @Size(max = 80) String customer,
    @NotNull @Email String email,
    @NotEmpty List<Line> lines) {

    public record Line(@NotBlank String sku, @Positive int quantity) {}
}
```

Nested records, lists of records and `Optional` records are checked too, without extra
annotations. A bad request gets one 400 response listing every problem:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "2 fields are invalid: email, lines[0].quantity",
  "errors": [
    { "field": "email", "message": "must be a valid email address" },
    { "field": "lines[0].quantity", "message": "must be greater than 0" }
  ]
}
```

| Constraint | Goes on | Fails when |
| --- | --- | --- |
| `@NotNull` | any reference type | the value is missing or `null` |
| `@NotBlank` | `String` | missing, empty or only whitespace |
| `@NotEmpty` | `String`, collection, map, array | missing or empty |
| `@Size(min, max)` | `String`, collection, map, array | the length is outside the range |
| `@Min(n)`, `@Max(n)` | numbers | the value is below or above `n` |
| `@Positive`, `@PositiveOrZero` | numbers | the value is `<= 0` or `< 0` |
| `@Email` | `String` | it isn't `name@domain.tld` |
| `@Pattern(regexp)` | `String` | the whole value doesn't match |

Apart from the `@Not…` constraints, `null` passes: add `@NotNull` to require a value. Every
constraint takes `message = "..."` to replace the default wording.

Mistakes fail the build with the fix, for example
`@Email goes on a String, but CreateOrderRequest.age is int` or
`@NotNull on Line.quantity never fails: a missing int becomes 0. Use Integer to require a value`.
Invalid `@Pattern` expressions are caught at compile time too.

The constraints also appear in the OpenAPI spec as `required`, `minLength`, `maximum`,
`format: email` and so on.

## Parameters

Constraints work on `@Query`, `@Param` and `@Header` parameters as well:

```java
@Get
public List<Order> list(@Query @Min(1) @Max(100) Integer limit,
                        @Header("X-Request-Id") String requestId) { ... }
```

For forms and file uploads, bind a record with `@Form` instead of `@Body`; see
[Files](files.md#uploads-and-forms).

A missing query parameter or header is `null`. For a primitive such as `int page` it's a 400
("Query parameter 'page' is required"), so use `Integer` when it's optional.

### Cookies

A handler that takes a `Context` reads and sets cookies. `Cookie.of` starts with the safe
settings (`HttpOnly`, `Secure`, `SameSite=Lax`, `Path=/`, gone when the browser closes), and
several cookies can go in one response:

```java
@Post("/preferences")
@Authenticated
public void save(@Body Preferences prefs, Context ctx) {
    ctx.cookie(Cookie.of("theme", prefs.theme()).httpOnly(false).maxAge(Duration.ofDays(365)));
}

String theme = ctx.cookie("theme").orElse("light");
ctx.cookie(Cookie.expired("theme"));         // deletes it
```

Values must be cookie-safe ASCII (encode others with Base64), `SameSite.NONE` needs `Secure`,
and `__Host-` names need `Secure`, `Path=/` and no domain; breaking a rule fails with the fix
rather than a cookie the browser silently drops. For sign-in, use [sessions](security.md#cookie-sessions-for-browsers).

### Your own parameter annotations

Like NestJS's `createParamDecorator`: mark an annotation with `@ParamSource` and give it a
`ParamResolver`. The processor calls the resolver for every parameter that carries the
annotation, and checks at compile time that the types fit.

```java
@ParamSource(TenantResolver.class)
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface CurrentTenant {}

public final class TenantResolver implements ParamResolver<Tenant> {
    public Tenant resolve(Context ctx) {
        return Tenant.of(ctx.header("X-Tenant").orElseThrow(() -> HttpStatusException.badRequest("Send X-Tenant")));
    }
}

@Get("/invoices")
public List<Invoice> invoices(@CurrentTenant Tenant tenant) { ... }
```

If the resolver is in the module's providers it's injected, so it can have dependencies.
Otherwise it needs a public no-argument constructor. Core's `@CurrentUser`
works this way.

## Async and await

Every request runs on its own virtual thread, so plain blocking code is already as scalable
as `async` code in Node: a database call parks the virtual thread, not an OS thread. You don't
need `async` for sequential code.

To run several things at once, use `async` and `await`:

```java
import static dev.blackmarlin.core.async.Async.*;

@Get("/{id}/profile")
public Profile profile(@Param UUID id) {
    Promise<User> user = async(() -> users.find(id));            // starts on its own virtual thread
    Promise<List<Order>> list = async(() -> orders.forUser(id)); // runs at the same time
    return new Profile(await(user), await(list));                // waits for both
}
```

`Promise` has the JavaScript methods you'd expect: `Promise.all`, `Promise.race`,
`Promise.resolve`, `Promise.reject`, `then`, `recover` (for `catch`), `whenDone` (for `finally`)
and `timeout(Duration)`. A route can return `Promise<T>` or any `CompletableFuture<T>`; the
wiring awaits it and responds with the value.

- `Context.current()` works inside `async(...)` tasks: they keep the current request.
- `await` rethrows unchecked exceptions unchanged, so an `HttpStatusException` thrown inside a
  task still sets the status. Checked exceptions arrive wrapped in `AsyncException`.
- `await(promise, Duration.ofSeconds(2))` gives up with `AsyncTimeoutException`; the task keeps
  running.
- Use `await(future)` for `CompletionStage`s from async clients such as `HttpClient.sendAsync`.
