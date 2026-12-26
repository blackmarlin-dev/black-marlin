---
title: Security overview
---

# Security overview

Routes are **denied by default**. Every route, or its controller, says who may call it, and the
build fails for a route that says nothing:

```
error: GET /orders/export (OrdersController.export) doesn't say who may call it, and routes are
  denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method
  or to OrdersController, or @Authenticated to the root module to make signed-in callers the
  app's default.
```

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
