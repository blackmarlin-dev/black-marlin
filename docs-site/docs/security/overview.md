---
title: Security overview
---

# Security overview

Routes are **denied by default**. Every route, or its controller, says who may call it, and the
build fails for a route that says nothing:

```text
HelloController.java:18: error: GET /hello (HelloController.hello) doesn't say who may
  call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or
  @Permission(...) to the method or to HelloController, or @Authenticated to the root
  module to make signed-in callers the app's default.
```

## Quick start

`marlin add security` adds `marlin-security` and an `auth/AuthModule` with a `JwtAuthenticator`:

```bash
marlin add security
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Updated src/main/resources/application-test.yml
Updated .env.example
Created src/main/java/com/example/shelf/auth/AuthModule.java
Updated src/main/java/com/example/shelf/AppModule.java
Next: auth/AuthModule provides a JwtAuthenticator: set JWT_SECRET in .env, or
  AUTH_ISSUER_URI and AUTH_AUDIENCE for an identity provider. Mark routes @Authenticated,
  @Roles(...) or @Permission(...), and @Public for open ones.
```

Then say who may call each route, and set `JWT_SECRET` in `.env` (or `AUTH_ISSUER_URI` and
`AUTH_AUDIENCE` for an identity provider):

```java
package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.entity.Bookmark;
import com.example.shelf.bookmarks.service.BookmarksService;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import java.util.List;

@Authenticated
@Controller("/bookmarks")
public class BookmarksController {

    private final BookmarksService service;

    public BookmarksController(BookmarksService service) {
        this.service = service;
    }

    @Get
    public List<Bookmark> findAll(@CurrentUser Principal caller) {
        return service.findAll(caller.subject());
    }
}
```

The [First steps](../introduction/first-steps/authentication-and-authorization.md) tutorial does
this end to end, with accounts.

## In this section

| Page | For |
| --- | --- |
| [Authentication](sign-in.md) | Recognising callers: JWTs from your app or an identity provider, API keys, your own |
| [Authorization](access-rules.md) | Who may call each route: roles, permissions, rules and groups |
| [Accounts and sessions](accounts.md) | Users in your own database, with passwords, tokens and cookie sessions |
| [MFA and 2FA](second-factors.md) | A second factor after the password |
| [OTP](one-time-codes.md) | One-time codes for your own flows |
| [OAuth2 and OIDC sign-in](social-sign-in.md) | Signing in with Google, GitHub, Microsoft and others |
| [Firebase Auth, App Check and Cloud Messaging](firebase.md) | Firebase ID tokens as sign-in, only the genuine app on chosen routes, and push messages through FCM |
| [Devices and networks](devices-and-networks.md) | Known devices, new-device alerts and risky networks |
| [CORS and headers](cors-and-headers.md) | Browsers on other origins, and the headers every response carries |
| [Hashing and encryption](hashing-and-encryption.md), [masking](masking.md) | Passwords, encrypted values and values hidden in responses |
| [Audit events](audit-events.md) | A record of sign-ins, denials and changes to access |

## The caller in a handler

`@CurrentUser Principal caller` gives the signed-in caller: `subject()`, `roles()`,
`permissions()` and `claims()`. The route's access check runs first, so it's never `null`.
Outside parameters, `Principal.current(ctx)` returns it.

## In tests

Tests don't need real tokens. In a `@MarlinTest`, sign in a test user for one test or a whole
class:

```java
@Test
@WithUser(subject = "ada", roles = "ADMIN")
void adminsCanDelete(TestClient client) {
    assertEquals(204, client.delete("/orders/7").status());
}

@Test
void othersCant(TestClient client) {
    var response = client.as(TestUser.of("bob").roles("USER")).delete("/orders/7");
    assertEquals(403, response.status());
}
```

Only apps started by `TestApp` accept test users, and only from their own client. Generated
controller tests use `@WithUser` once the app has security. For `@SecondFactor` routes,
`TestUser.of("ada").secondFactor()` signs in with one just now, and `.secondFactorAt(instant)`
with an older one.

`marlin new` also writes an `AccessTest` that calls every protected route as a stranger: 401
without credentials, 403 for a signed-in caller without the route's roles or permissions, and
401 for one without a `@SecondFactor` route's second factor. New routes are covered without
writing anything:

```java
@MarlinTest(AppModule.class)
class AccessTest {

    @TestFactory
    Stream<DynamicTest> everyProtectedRouteRefusesStrangers(TestApp app) {
        return AccessContract.verify(app);
    }
}
```

Rules need real data, so `AccessContract` checks only their 401. Test a rule's yes and no with
`client.as(TestUser.of("ada"))`.

## Coming from Spring Boot or NestJS

| Spring Boot (Spring Security) | NestJS | Black Marlin |
| --- | --- | --- |
| A `SecurityFilterChain` bean with request matchers | Guards on controllers, open by default | An annotation on each route or controller, denied by default |
| `oauth2ResourceServer().jwt()` with `issuer-uri` | `@nestjs/passport` with `passport-jwt` | `JwtAuthenticator` with `auth.issuer-uri` |
| `@AuthenticationPrincipal` | A custom `@User()` decorator | `@CurrentUser Principal` |
| `@WithMockUser` | A signed test token | `@WithUser` or `client.as(TestUser.of("ada"))` |

## When it fails

**A protected route, and no authenticator.** The app doesn't start, rather than answer 401 to
everyone:

```text
IllegalStateException: com.example.shelf.bookmarks.controller.BookmarksController#findAll
  needs a signed-in caller, but no Authenticator is provided, so every call would get 401.
  Provide one, for example JwtAuthenticator from marlin-security (`marlin add security`), or
  mark the route @Public.
```

**`JwtAuthenticator` has no key.** In production, without `JWT_SECRET` or an identity provider:

```text
IllegalStateException: JwtAuthenticator needs a key source: issuerUri(...) for tokens from
  an OIDC identity provider, jwksUri(...) or publicKey(...), or secret(...) for HS256
  tokens this app issues. In config: auth.issuer-uri or auth.jwt-secret.
```

The build errors for access annotations are on the [Authorization](access-rules.md#when-it-fails)
page.

## Related pages

- [Guards](../overview/guards.md): checks of your own, after the access rule
- [First steps, part 4](../introduction/first-steps/authentication-and-authorization.md): accounts and access rules in an app
- [Secrets](../overview/configuration.md#secrets): keeping `JWT_SECRET` out of git
