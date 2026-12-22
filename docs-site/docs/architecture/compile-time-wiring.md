---
title: Compile-time wiring & DI
---

# Compile-time wiring & DI

Most Java frameworks wire dependencies and routes at startup using **classpath scanning**, **runtime reflection**, and **dynamic proxies**. That convenience has a cost: slow startup, opaque stack traces, and configuration errors discovered only in production.

Black Marlin takes a different approach: **`marlin-processor`** resolves your entire application at compile time and writes **plain, readable Java source** under `build/generated/sources/annotationProcessor`.

## What gets generated

When you compile a Black Marlin project (`./gradlew build` or `marlin dev`), the annotation processor produces:

| Generated artifact | Purpose | Example |
| --- | --- | --- |
| `<Module>_Wiring.java` | Instantiates providers in dependency order, registers them in `Container`, and registers routes on `MarlinApp`. | `UsersModule_Wiring.java` |
| `<Service>_Transactional.java` | Generated subclass for `@Transactional` classes that wraps public methods in `transactions.inTransaction(...)`. | `TransfersService_Transactional.java` |
| `<Record>_Validator.java` | Plain `if`-check validation for `@Body` and nested records, with zero reflection. | `CreateOrderRequest_Validator.java` |
| `<Entity>_Repository.java` | Plain JDBC implementation of `CrudRepository` and custom `@Query` methods, with SQL constants at the top. | `Orders_Repository.java` |
| `<Enum>_Stored.java` | Code mapping helpers for enums annotated with `@Stored`. | `OrderStatus_Stored.java` |
| `marlin-metadata.json` | Machine-readable graph of modules, routes, config keys, roles/permissions, and topics read by the `marlin` CLI. | `META-INF/marlin/marlin-metadata.json` |

## Inspecting generated wiring

Open any `<Module>_Wiring.java` in your IDE, set a breakpoint, and step through it like hand-written code:

```java
public void wire(Container c, MarlinApp app) {
    var usersRepository = c.provide(UsersRepository.class, () -> new UsersRepository(db));
    var usersService = c.provide(UsersService.class, () -> new UsersService(usersRepository, usersConfig));
    var usersController = c.provide(UsersController.class, () -> new UsersController(usersService));

    app.route(HttpMethod.GET, "/users/{id}", List.of(), ctx -> {
        var id = ctx.pathParam("id", java.util.UUID.class);
        var result = usersController.findOne(id);
        ctx.json(result);
    }, "com.example.users.UsersController#findOne");
}
```

Notice two things:
1. **No reflection or proxies**: every `new` call and route handler is a direct Java invocation.
2. **Test overrides work cleanly**: `c.provide(Type.class, () -> ...)` checks if a test registered an `.override(Type.class, fake)` before calling the factory lambda, so tests can swap any provider without mocking frameworks.

## Compile-time checks (fail the build, not production)

Because the processor sees the entire module graph, routes, and schemas during `javac`, it catches structural mistakes immediately—and every error message names the exact fix:

| Mistake | Compile-time error |
| --- | --- |
| Missing provider | `UsersService needs Db, but UsersModule doesn't provide it and none of its imports export it. Add Db to providers, or import a module that exports it.` |
| Dependency cycle | `Dependency cycle: A -> B -> A. Break it by moving shared logic into a third provider.` |
| Module import cycle | `Module import cycle: OrdersModule -> PaymentsModule -> OrdersModule. Move the providers they share into a module both import, and drop one of the imports.` |
| Missing access rule | `GET /orders/export (OrdersController.export) doesn't say who may call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...) to the method or to OrdersController.` |
| Unknown path parameter | `@Param("uid") doesn't match the path /users/{id}. Path parameters: [id].` |
| Cross-module config leak | `OrdersService asks for PaymentsConfig, which is scoped to PaymentsModule. Ask for it from a provider in PaymentsModule, or add PaymentsConfig to PaymentsModule's exports and import PaymentsModule into OrdersModule.` |
| Multiple constructors | `UsersService has 2 public constructors. Keep exactly one: Black Marlin injects through it.` |
| Ambiguous interface | `Checkout needs PaymentGateway, and StripeGateway and FakeGateway are all PaymentGateway. Inject the one you want by its class, or keep one of them in providers.` |
| `final` transactional class | `PaymentsService uses @Transactional, so it can't be final: Black Marlin adds transactions in a generated subclass. Remove final from PaymentsService.` |

## How the CLI uses `marlin-metadata.json`

The `marlin` CLI (written in Rust) never parses your Java source with fragile regexes to understand your app. Instead, it reads `marlin-metadata.json` emitted by `marlin-processor`. That is why `marlin routes`, `marlin graph`, `marlin explain`, and `marlin doctor` are instant and always match what `javac` compiled.
