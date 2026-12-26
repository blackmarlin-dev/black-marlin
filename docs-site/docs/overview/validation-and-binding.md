---
title: Validation & parameter binding
---

# Validation & parameter binding

In Black Marlin, parameter binding, type conversion, and input validation happen **before** your controller handler runs, using plain Java code generated at compile time—with no runtime reflection.

## Validating request bodies

Put constraints from `dev.blackmarlin.validation.*` on the components of a request `record`. At compile time, `marlin-processor` generates a `<Record>_Validator` class (for example, `CreateOrderRequest_Validator`), and the route wiring invokes it automatically before calling your controller method:

```java
import dev.blackmarlin.validation.*;
import java.util.List;

public record CreateOrderRequest(
    @NotBlank @Size(max = 80) String customer,
    @NotNull @Email String email,
    @NotEmpty List<Line> lines) {

    public record Line(@NotBlank String sku, @Positive int quantity) {}
}
```

Nested records, lists of records, and `Optional<Record>` fields are validated recursively without extra annotations. When validation fails, Black Marlin returns a single `400 Bad Request` RFC 9457 problem response listing every invalid field:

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

### Built-in constraints

| Constraint | Applies to | Fails when |
| --- | --- | --- |
| `@NotNull` | Any reference type | Value is missing or `null` |
| `@NotBlank` | `String` | Missing, empty, or whitespace only |
| `@NotEmpty` | `String`, `Collection`, `Map`, array | Missing or empty |
| `@Size(min, max)` | `String`, `Collection`, `Map`, array | Length/size is outside `[min, max]` |
| `@Min(n)`, `@Max(n)` | Numeric types | Value is `< n` or `> n` |
| `@Positive`, `@PositiveOrZero` | Numeric types | Value is `<= 0` or `< 0` |
| `@Email` | `String` | Not a valid `name@domain.tld` address |
| `@Pattern(regexp)` | `String` | Whole value does not match `regexp` |

:::note Nullability and custom messages
Except for `@NotNull`, `@NotBlank`, and `@NotEmpty`, `null` values pass validation—combine with `@NotNull` to require a field. Every constraint accepts `message = "..."` to override the default error text.
:::

### Compile-time safety

Mistakes in validation annotations fail the build with a message that names the fix:

- `@Email goes on a String, but CreateOrderRequest.age is int`
- `@NotNull on Line.quantity never fails: a missing int becomes 0. Use Integer to require a value.`
- Invalid regular expressions in `@Pattern` are caught at compile time.

All constraints are also reflected automatically in the generated OpenAPI specification (`/docs`) as `required`, `minLength`, `maxLength`, `minimum`, `maximum`, and `format: email`.

## Validating route parameters

Constraints also work directly on `@Query`, `@Param`, and `@Header` parameters:

```java
@Get
public List<Order> list(
        @Query @Min(1) @Max(100) Integer limit,
        @Header("X-Request-Id") @NotBlank String requestId) {
    ...
}
```

- A missing `@Query` or `@Header` binds as `null` for reference types (`String`, `Integer`, `UUID`).
- A primitive parameter (`int page`, `boolean active`) is treated as required and fails with `400 Bad Request` (`Query parameter 'page' is required`) if omitted.
- Type conversion failures (such as a non-UUID string for `@Param UUID id`) automatically return `400 Bad Request`.

For URL-encoded forms and multipart file uploads, bind a record with `@Form` instead of `@Body`; see [Files & uploads](../techniques/files.md#uploads-and-forms).

## Custom parameter resolvers (`@ParamSource`)

You can define your own parameter binding annotations by marking an annotation with `@ParamSource` and pointing it to a `ParamResolver<T>` implementation:

```java
package com.example.tenancy;

import dev.blackmarlin.annotations.ParamSource;
import java.lang.annotation.*;

@ParamSource(TenantResolver.class)
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface CurrentTenant {}
```

Implement `ParamResolver<T>`:

```java
package com.example.tenancy;

import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.ParamResolver;

public final class TenantResolver implements ParamResolver<Tenant> {

    @Override
    public Tenant resolve(Context ctx) {
        String id = ctx.header("X-Tenant")
            .orElseThrow(() -> HttpStatusException.badRequest("Send X-Tenant header"));
        return Tenant.of(id);
    }
}
```

Use it in any controller method:

```java
@Authenticated
@Controller("/invoices")
public class InvoicesController {

    private final InvoiceService invoices;

    public InvoicesController(InvoiceService invoices) {
        this.invoices = invoices;
    }

    @Get
    public List<Invoice> list(@CurrentTenant Tenant tenant) {
        return invoices.forTenant(tenant);
    }
}
```

- If `TenantResolver` is listed in the module's `providers`, Black Marlin injects its constructor dependencies (such as a `TenantsRepository` or `Config`).
- Otherwise, `TenantResolver` must have a public no-argument constructor.
- The annotation processor verifies at compile time that the parameter type matches `ParamResolver<T>`.
- Black Marlin's built-in `@CurrentUser` annotation works using this exact `@ParamSource` mechanism.

## Testing

Send an invalid body and read the problem's `errors`. This test is from the
[First steps](../introduction/first-steps/validation-and-errors.md) app, whose bookmark needs a
`url` starting with `http://` or `https://` and a `title` that isn't blank:

```java
package com.example.shelf.bookmarks.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class CreateBookmarkValidationTest {

    @Test
    @SuppressWarnings("unchecked")
    void anInvalidBodyListsEveryField(TestClient client) {
        var response = client.as(TestUser.of("ada")).post("/bookmarks", Map.of("url", "ftp://x", "title", ""));
        assertEquals(400, response.status());

        var problem = (Map<String, Object>) response.json();
        var fields = ((List<Map<String, Object>>) problem.get("errors")).stream()
            .map(error -> error.get("field"))
            .sorted()
            .toList();
        assertEquals(List.of("title", "url"), fields);
    }
}
```

The response it checks:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "2 fields are invalid: url, title",
  "errors": [
    { "message": "must start with http:// or https://", "field": "url" },
    { "message": "must not be blank", "field": "title" }
  ]
}
```

`marlin g test c BookmarksController` writes a 400 test for each constraint of each route's body.

## Coming from Spring Boot or NestJS

| Spring Boot (Bean Validation) | NestJS (class-validator) | Black Marlin |
| --- | --- | --- |
| `@Valid @RequestBody` | `ValidationPipe` | Nothing to add: `@Body` records are always checked |
| `@NotBlank`, `@Size`, `@Email`, `@Pattern` | `@IsNotEmpty()`, `@Length()`, `@IsEmail()`, `@Matches()` | `@NotBlank`, `@Size`, `@Email`, `@Pattern` from `dev.blackmarlin.validation` |
| `@Valid` on a nested field | `@ValidateNested()` with `@Type(() => Line)` | Nothing to add: nested records are checked |
| A `ConstraintValidator` | A custom decorator with `registerDecorator` | Not yet: check in a service that throws `HttpStatusException.badRequest(...)`; `marlin g va` writes one |
| Type conversion by `ConversionService` | `ParseIntPipe`, `ParseUUIDPipe` | The parameter's type: `int`, `UUID`, an enum |
| `HandlerMethodArgumentResolver` | `createParamDecorator` | [`@ParamSource`](#custom-parameter-resolvers-paramsource) |

Validators are generated code, not reflection, so a constraint on the wrong type is a build
error rather than a surprise at runtime.

## When it fails

**A constraint is on a type it can't check:**

```text
CreateBookmarkRequest.java:14: error: @Email goes on a String, but
  CreateBookmarkRequest.rank is int. Change the type or remove @Email.
```

**A `@Pattern` isn't a valid regular expression.** The message quotes Java's own explanation:

```text
CreateBookmarkRequest.java:13: error: @Pattern on CreateBookmarkRequest.title isn't a
  valid regular expression: Unclosed character class near index 3. Fix the expression.
```

## Related pages

- [Controllers](controllers.md): `@Body`, `@Query`, `@Param`, `@Header` and `@Form`
- [Exception handling](errors.md): the problem response a failed check answers with
- [Files and uploads](../techniques/files.md): `@Form` records and `Upload`
- [OpenAPI](../apis/openapi.md): how constraints appear in the contract
- [TypeScript client](../apis/typescript-client.md): the same checks in the browser, from `validators`
