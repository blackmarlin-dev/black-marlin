---
title: Programming styles
---

# Programming styles

Black Marlin has one core and several programming styles on top of it. Each style is a separate
module that turns your code into routes, middleware and providers in the shared core.

| Style | Module | Status |
| --- | --- | --- |
| NestJS style (default) | `marlin-style-modules` | Available |
| Express style | `marlin-style-express` | Planned, built after the NestJS style |
| More (e.g. a Kotlin DSL) | Through the Style SPI | The SPI opens after 1.0 |

## The Express style (planned)

```java
void main() {
    var db = Db.builder().fromEnv().poolSize(10).build();
    var users = new UsersService(new UsersRepository(db));

    Marlin.app()
        .use(requestLogger())
        .get("/users/{id}", ctx -> ctx.json(users.findById(ctx.pathParam("id", UUID.class))))
        .post("/users", ctx -> ctx.status(201).json(users.create(ctx.body(CreateUserRequest.class))))
        .listen(8080);
}
```

It will register routes through the same `MarlinApp.route(...)` call generated module wiring uses,
so the two styles can live in one app.

## Fluent builders

Everything Marlin creates is configured with a fluent builder that validates in `build()`: the
app, database pools, HTTP clients, guards, agents, MCP servers. Application classes keep plain
constructors; the generated wiring calls them.
