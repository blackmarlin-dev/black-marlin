---
title: 1. Create the app
---

# 1. Create the app

In this part you create the project, run it, and add a route with a test.

## Create the project

```bash
marlin new shelf
```

```text
Created shelf in shelf
  Package:   com.example.shelf
  Style:     modules (NestJS style)
  Layout:    layer (controller/, service/, repository/, dto/ ... inside each module)
  Server:    helidon (Helidon WebServer)
  Logs:      text (set marlin.log.format: json for log collectors)
  Features:  openapi, dev-ui
  Deploy:    Dockerfile, .dockerignore

Next:
  cd shelf
  cp .env.example .env
  marlin dev
```

`com.example` is a placeholder. For a real project, pass `--package com.yourcompany.shelf`, or set
it once for every new project with `marlin defaults set package-prefix com.yourcompany`.

Then commit the starting point. Commands that change several files, such as `marlin g res` in
part 2, refuse to run on uncommitted changes, so each change is easy to review on its own:

```bash
cd shelf
git add -A && git commit -m "Create shelf"
```

## Run it

```bash
cp .env.example .env
marlin dev
```

```text
  ◆ Black Marlin 0.1.0  ·  shelf  ·  ready

    listening  http://127.0.0.1:6275
    docs       http://127.0.0.1:6275/docs
    dev ui     http://127.0.0.1:6275/_marlin
    profile    dev
    routes     1 route · modules style · helidon engine on virtual threads
```

`marlin dev` runs the app with the `dev` profile and restarts it when you save a file. Open:

- [http://localhost:6275/hello?name=Marlin](http://localhost:6275/hello?name=Marlin), the sample
  route;
- [/docs](http://localhost:6275/docs), Swagger UI for the app's routes, made from the code;
- [/_marlin](http://localhost:6275/_marlin), the [Dev UI](../../fundamentals/dev-mode.md): routes,
  modules, configuration and logs. It exists only in the `dev` profile.

![The Dev UI's Modules section for the new app: AppModule imports HelloModule, which has HelloController](/img/docs/dev-ui-modules.webp)

Port 6275 spells MARL on a phone keypad. If another app has it, `marlin dev` takes the next free one.

## What's in the project

```text
shelf/
├── marlin.yml            # read by the marlin CLI, not by the app
├── build.gradle.kts      # dependencies; marlin add edits it between markers
├── .env.example          # the settings the app reads from the environment
├── Dockerfile
└── src/
    ├── main/java/com/example/shelf/
    │   ├── Main.java
    │   ├── AppModule.java
    │   └── hello/
    │       ├── HelloModule.java
    │       └── controller/HelloController.java
    ├── main/resources/application.yml   # plus application-dev.yml, -test.yml, -prod.yml
    └── test/java/com/example/shelf/...
```

`Main` starts the app from its root module:

```java title="src/main/java/com/example/shelf/Main.java"
package com.example.shelf;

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

An app is a tree of **modules**. `AppModule` is the root and imports the others:

```java title="src/main/java/com/example/shelf/AppModule.java"
package com.example.shelf;

import com.example.shelf.hello.HelloModule;
import dev.blackmarlin.annotations.Module;

/** The root module. `marlin generate module` adds new modules to its imports. */
@Module(imports = HelloModule.class)
public final class AppModule {
}
```

A module lists what it owns: its controllers, the classes it creates and injects (providers),
and the modules it needs. `HelloModule` owns one controller:

```java title="src/main/java/com/example/shelf/hello/HelloModule.java"
package com.example.shelf.hello;

import com.example.shelf.hello.controller.HelloController;
import dev.blackmarlin.annotations.Module;

@Module(controllers = HelloController.class)
public final class HelloModule {
}
```

Nothing is found by scanning the classpath. At build time, Marlin's annotation processor reads
these annotations and writes plain Java that creates each object and registers each route. You
can open that code (`build/generated/sources/annotationProcessor`), step through it in a debugger,
and a missing dependency fails the build instead of the start-up.
[Compile-time wiring](../../fundamentals/compile-time-wiring.md) shows what it writes.

## Add a route

A **controller** turns HTTP requests into method calls. Add a route that takes the name from the
path:

```java title="src/main/java/com/example/shelf/hello/controller/HelloController.java"
package com.example.shelf.hello.controller;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;

// Routes are denied by default: each says who may call it with @Public, @Authenticated,
// @Roles(...) or @Permission(...).
@Public
@Controller("/hello")
public class HelloController {

    public record Greeting(String message) {
    }

    @Get
    public Greeting hello(@Query("name") String name) {
        return new Greeting("Hello, " + (name == null ? "world" : name) + "!");
    }

    @Get("/{name}")
    public Greeting helloTo(@Param String name) {
        return new Greeting("Hello, " + name + "!");
    }
}
```

- `@Controller("/hello")` puts every route of the class under `/hello`.
- `@Get("/{name}")` with `@Param String name` reads the name from the path; `@Query("name")` reads
  it from `?name=`.
- The record you return is written as JSON: `{"message":"Hello, Ada!"}`.

`marlin dev` has restarted the app by the time you've saved:

```bash
curl localhost:6275/hello/Ada
# {"message":"Hello, Ada!"}
```

### Routes are denied by default

`@Public` on the class says anyone may call these routes. Every route must say who may call it.
Take `@Public` away and the build stops:

```text
HelloController.java:24: error: GET /hello/{name} (HelloController.helloTo) doesn't
say who may call it, and routes are denied by default. Add @Public, @Authenticated,
@Roles(...) or @Permission(...) to the method or to HelloController, or @Authenticated
to the root module to make signed-in callers the app's default.
```

So a route can't go to production open by accident. You'll use `@Authenticated` in part 4.

## Test it

The project came with a test for the sample route. Add one for yours:

```java title="src/test/java/com/example/shelf/hello/controller/HelloControllerTest.java"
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
        assertEquals("Hello, Marlin!", response.json(HelloController.Greeting.class).message());
    }

    @Test
    void greetsByName(TestClient client) {
        var response = client.get("/hello/Ada");
        assertEquals(200, response.status());
        assertEquals("Hello, Ada!", response.json(HelloController.Greeting.class).message());
    }
}
```

`@MarlinTest(AppModule.class)` starts the whole app once for the class, on a free port, with the
`test` profile. `TestClient` calls it over real HTTP, so the test goes through routing, JSON and
access checks the way a client's request does. Run the tests:

```bash
marlin test
```

```text
BUILD SUCCESSFUL in 9s
```

The project also has `AccessTest`: it calls every route that isn't `@Public` without credentials
and expects 401 or 403. Routes you add later are covered without writing anything.

:::tip Coming from NestJS
| NestJS | Black Marlin |
| --- | --- |
| `@Module({ imports, controllers, providers, exports })` | `@Module(imports = ..., controllers = ..., providers = ..., exports = ...)` |
| `@Controller('hello')`, `@Get(':name')` | `@Controller("/hello")`, `@Get("/{name}")` |
| `@Param('name')`, `@Query('name')` | `@Param String name`, `@Query("name") String name` |
| `nest start --watch` | `marlin dev` |
| `Test.createTestingModule(...)` and supertest | `@MarlinTest(AppModule.class)` and `TestClient` |
:::

:::tip Coming from Spring Boot
| Spring Boot | Black Marlin |
| --- | --- |
| `@RestController`, `@RequestMapping("/hello")` | `@Controller("/hello")` |
| `@GetMapping("/{name}")`, `@PathVariable` | `@Get("/{name}")`, `@Param` |
| `@RequestParam` | `@Query` |
| Component scanning | Modules list their classes; nothing is scanned |
| `@SpringBootTest(webEnvironment = RANDOM_PORT)` | `@MarlinTest(AppModule.class)` |
:::

## Commit

```bash
git add -A && git commit -m "Greet by name"
```

**Next:** [2. Bookmarks in Postgres](bookmarks-in-postgres.md).
