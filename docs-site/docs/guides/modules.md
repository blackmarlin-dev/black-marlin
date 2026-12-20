---
title: Modules and wiring
---

# Modules and wiring

## Modules

```java
@Module(
    imports = AuthModule.class,
    controllers = UsersController.class,
    providers = {UsersService.class, UsersRepository.class},
    exports = UsersService.class
)
public final class UsersModule {}
```

- **imports**: modules whose exported providers this module may use.
- **providers**: objects the module creates. They're private unless exported.
- **exports**: what importing modules may use.
- **controllers**: classes with route methods.
- **config**: [`@Config` records](configuration.md#config-scoped-to-a-module) only this module may
  read; add one to `exports` to share it.

Providers use constructor injection, with exactly one public constructor.

:::tip Import the annotation explicitly
`java.lang.Module` also exists, so `import dev.blackmarlin.annotations.*;` makes `@Module`
ambiguous. Import `dev.blackmarlin.annotations.Module` by name; generated code does.
:::

## Factory providers

Objects built with a builder come from a static `@Provides` method:

```java
@Module(exports = Db.class)
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }
}
```

`Config`, `MarlinApp` and `Container` are always available to inject.

You can inject an interface or superclass when exactly one available provider is one. With
`StripeGateway implements PaymentGateway` in providers, a constructor asking for
`PaymentGateway` gets the `StripeGateway`. If two providers match, the build fails and names
both. Inject the class you want instead.

## Controllers

```java
@Controller("/users")
@Authenticated              // who may call: @Public, @Authenticated, @Roles or @Permission
public class UsersController {

    @Get("/{id}")
    public User findOne(@Param UUID id) { ... }

    @Get
    public List<User> search(@Query("email") String email) { ... }

    @Post
    @Status(201)
    public User create(@Body CreateUserRequest request) { ... }
}
```

| Annotation | Binds |
| --- | --- |
| `@Param` | A path parameter. String, UUID, int, long, double, boolean, enums. A bad value gets 400. |
| `@Query` | A query parameter, or `null` when absent (400 for a missing primitive). |
| `@Header` | A request header, such as `@Header("X-Request-Id") String requestId`. |
| `@Body` | The JSON body. Missing, malformed or [invalid](requests.md) gets 400 naming the field; a `Content-Type` other than `application/json` (or `+json`) gets 415. |
| `@CurrentUser` and your own | Any annotation marked [`@ParamSource`](requests.md#your-own-parameter-annotations). |
| `Context` | The request/response, when you need full control. |

Return a value to send it as JSON; return `void` for 204 (or the `@Status` you set). A
`Promise<T>` or `CompletableFuture<T>` is awaited first; see [async and await](requests.md#async-and-await). Throw
`HttpStatusException` for errors; clients get an RFC 9457 problem document.

## Guards

A guard implements `Guard` and is a provider. Return `false` for 403, or throw
`HttpStatusException.unauthorized(...)` for 401.

Interceptors (`@UseInterceptors`), `@Idempotent` routes and `@Transactional` methods are covered
in [Interceptors, idempotency and transactions](interceptors.md).

## The generated wiring

For each module the processor writes `<Module>_Wiring.java` under
`build/generated/sources/annotationProcessor`:

```java
public void wire(Container c, MarlinApp app) {
    var usersRepository = new com.example.users.UsersRepository();
    c.register(com.example.users.UsersRepository.class, usersRepository);
    var usersService = new com.example.users.UsersService(usersRepository);
    ...
    app.route(HttpMethod.GET, "/users/{id}", List.of(), ctx -> {
        var result = usersController.findOne(ctx.pathParam("id", java.util.UUID.class));
        ctx.json(result);
    }, "com.example.users.UsersController#findOne");
}
```

## Build-time checks

Cycles fail the build, between providers and between modules, so there's no `forwardRef` as in
NestJS: a cycle means two classes share something that belongs in a third.

| Mistake | Error |
| --- | --- |
| Missing provider | `UsersService needs Db, but UsersModule doesn't provide it and none of its imports export it. Add Db to providers, or import a module that exports it.` |
| Cycle | `Dependency cycle: A -> B -> A. Break it by moving shared logic into a third provider.` |
| Modules importing each other | `Module import cycle: OrdersModule -> PaymentsModule -> OrdersModule. ... Move the providers they share into a module both import, and drop one of the imports.` |
| Wrong parameter | `@Param("uid") doesn't match the path /users/{id}. Path parameters: [id].` |
| Config read outside its module | `OrdersService asks for PaymentsConfig, which is scoped to PaymentsModule. Ask for it from a provider in PaymentsModule, or add PaymentsConfig to PaymentsModule's exports and import PaymentsModule into OrdersModule.` |
| Two constructors | `UsersService has 2 public constructors. Keep exactly one: Black Marlin injects through it.` |
| Route conflict | Fails at startup, naming both handlers. |
| Two providers of an injected interface | `Checkout needs PaymentGateway, and StripeGateway and FakeGateway are all PaymentGateway. Inject the one you want by its class, or keep one of them in providers.` |
| `final` transactional class | `PaymentsService uses @Transactional, so it can't be final: Black Marlin adds transactions in a generated subclass. Remove final from PaymentsService.` |
