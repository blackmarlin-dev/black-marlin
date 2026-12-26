---
title: Programming styles
---

# Programming styles

Black Marlin is built around a single shared core—one router, one middleware pipeline, one DI container, and one lifecycle—with pluggable **programming styles** on top through the `Style` SPI.

## Available & planned styles

| Style | Module | Status | Best for |
| --- | --- | --- | --- |
| **NestJS-style modules** (default) | `marlin-style-modules` | Available | Structured teams, multi-module services, compile-time boundary checks, CLI generation |
| **Express-style routes** | `marlin-style-express` | Planned | Single-file prototypes, tiny webhook receivers, minimal boilerplate |
| **Custom styles (e.g., Kotlin DSL)** | `Style` SPI | Opens after 1.0 | Custom routing DSLs on the same core runtime |

## NestJS-style modules (default)

By default, `marlin new my-api` sets up `marlin-style-modules`:

```java
@Module(
    imports = {DatabaseModule.class, UsersModule.class}
)
public final class AppModule {}

void main(String[] args) {
    Marlin.create(AppModule.class, args)
        .globalPrefix("/api")
        .use(Middlewares.requestLogger())
        .listen();
}
```

Everything—modules, controllers, providers, guards, interceptors, and validation—is checked at compile time by `marlin-processor`.

## Express-style routes (planned)

For small services or prototypes where a single file is clearest, `marlin-style-express` will let you register routes directly on `Marlin.app()`:

```java
void main() {
    var db = Db.builder().fromEnv().poolSize(10).build();
    var users = new UsersService(new UsersRepository(db));

    Marlin.app()
        .use(Middlewares.requestLogger())
        .get("/users/{id}", ctx -> ctx.json(users.findById(ctx.pathParam("id", UUID.class))))
        .post("/users", ctx -> ctx.status(201).json(users.create(ctx.body(CreateUserRequest.class))))
        .listen(6275);
}
```

Because both styles compile down to `MarlinApp.route(...)` and share the same `HttpPipeline`, a team will be able to start with Express-style routes and introduce `@Module` packages later with `marlin g module users` without rewriting the service.

## Fluent builders everywhere

Across all styles, everything Black Marlin creates is configured through a fluent builder that validates eagerly in `.build()` and fails with a message naming the bad setting:
- `Marlin.create(...)` / `MarlinApp`
- `Db.builder()`
- `HttpClient.builder()`
- `Middlewares.cors()`
- `Agent.builder()` and `McpServer.builder()`
- `TestApp.builder(...)`

Application classes (services, repositories, controllers) keep plain constructors; the generated wiring calls them.
