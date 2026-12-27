---
title: Programming styles
---

# Programming styles

A style is how you declare routes and dependencies. Black Marlin 0.1 has one, NestJS-style
modules, and it's what `marlin new` sets up. An Express style, with routes registered in code,
comes next. Both sit on the same core: one router, one middleware pipeline, one container and
one lifecycle, so an app could start in one and move to the other without rewriting its
services.

| Style | Module | Status |
| --- | --- | --- |
| NestJS-style modules | `marlin-style-modules` | Available; the default |
| Express-style routes | `marlin-style-express` | Planned, after 0.1 |
| Your own, such as a Kotlin DSL | The `Style` SPI | The SPI stays internal until 1.0 |

## NestJS-style modules

Modules group controllers and providers, and say what they import and export. The processor
checks the whole graph while it compiles, and writes the code that wires it:

```java
package com.example.shop;

import com.example.shop.auth.AuthModule;
import com.example.shop.hello.HelloModule;
import dev.blackmarlin.annotations.Module;

/** The root module. `marlin generate module` adds new modules to its imports. */
@Module(imports = {HelloModule.class, AuthModule.class})
public final class AppModule {
}
```

```java
package com.example.shop;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.http.Middlewares;

/** Starts the app: `marlin dev` while developing, `marlin start prod` in production. */
public final class Main {

    void main(String[] args) {
        Marlin.create(AppModule.class, args)
            .use(Middlewares.requestLogger())
            .listen();
    }
}
```

`Marlin.create` returns the app before it starts, so `Main` can add global middleware,
interceptors, a `globalPrefix("/api")` or an `onError` handler. See [Modules](../overview/modules.md)
and [Compile-time wiring](compile-time-wiring.md).

## Express-style routes (planned)

For a small service or a webhook receiver, where one file is clearest. This is the API the
placeholder module documents; it isn't available in 0.1:

```java
void main() {
    var db = Db.builder().fromEnv().poolSize(10).build();
    var users = new UsersService(new UsersRepository(db));

    Marlin.app()
        .use(Middlewares.requestLogger())
        .get("/users/{id}", ctx -> ctx.json(
            users.findById(ctx.pathParam("id", UUID.class))))
        .post("/users", ctx -> ctx.status(201)
            .json(users.create(ctx.body(CreateUserRequest.class))))
        .listen(6275);
}
```

Its routes will register through `MarlinApp.route(...)`, the call the generated module wiring
makes, so they run the same [request lifecycle](request-lifecycle.md).

## Builders for what Marlin creates

In every style, the objects Marlin creates for you are configured with builders that check their
settings in `build()` and name the bad one:

- `Db.builder()` for a database pool;
- `Middlewares.cors()` for CORS;
- `JwtAuthenticator.builder()` for signing callers in;
- `Agent.builder()` and `McpServer.builder()` for AI agents and MCP servers;
- `TestApp.builder(AppModule.class)` for tests.

Your own classes (services, repositories, controllers) keep plain constructors, and the
generated wiring calls them. For builders on your own records, see
[Builders and withers](builders-and-withers.md).

## Coming from Spring Boot, NestJS or Express

| Spring Boot | NestJS | Express | Black Marlin |
| --- | --- | --- | --- |
| Packages found by `@ComponentScan` | `@Module` | — | `@Module` (modules style) |
| `@RestController` | `@Controller()` | `app.get(...)` | `@Controller`, or `app.get(...)` in the Express style |
| `SpringApplication.run(App.class)` | `NestFactory.create(AppModule)` | `express()` | `Marlin.create(AppModule.class, args)` |

## Related pages

- [Modules](../overview/modules.md): imports, exports and `@Global`
- [Controllers](../overview/controllers.md): routes in the modules style
- [Compile-time wiring](compile-time-wiring.md): what the processor writes
- ADR 0001 in the repository: why the NestJS style came first
