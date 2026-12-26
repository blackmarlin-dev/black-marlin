---
title: Providers
---

# Providers

Providers are a fundamental concept in Black Marlin. Many of the basic classes in your application—services, repositories, factories, helpers, guards, and interceptors—are treated as providers. The main idea of a provider is that it can be **injected** as a dependency into other classes through constructor injection.

```mermaid
flowchart BT
  Db["Db (@Provides)"] --> Repo["UsersRepository (@Repository)"]
  Repo --> Svc["UsersService (@Injectable)"]
  Cfg["UsersConfig (@Config)"] --> Svc
  Svc --> Ctrl["UsersController (@Controller)"]
```

Unlike frameworks that rely on runtime reflection or classpath scanning, Black Marlin resolves the entire dependency graph **at compile time** and generates plain Java constructor calls in `<Module>_Wiring.java`.

## Quick start

`marlin g s` writes a service and a test for it, and lists the service in its module's
`providers`. Here a `tags` module comes first, so the service goes in it:

```bash
marlin g m tags
git commit -am "Tags module"   # marlin g asks for a clean git tree, or --force
marlin g s tags
```

```text
Created src/main/java/com/example/shelf/tags/TagsModule.java
Registered TagsModule in src/main/java/com/example/shelf/AppModule.java (imports)
Created src/main/java/com/example/shelf/tags/service/TagsService.java
Created src/test/java/com/example/shelf/tags/service/TagsServiceTest.java
Registered TagsService in src/main/java/com/example/shelf/tags/TagsModule.java (providers)
```

Without a module of that name, the service goes in the root module's `providers`. What the
service needs, it asks for in its constructor.

## Services (`@Injectable`)

A service encapsulates business logic and data access orchestration. Mark a provider class with `@Injectable` (or `jakarta.inject.Singleton`) and list it in a module's `providers`:

```java
package com.example.users;

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.UUID;

@Injectable
public class UsersService {

    private final UsersRepository repository;

    public UsersService(UsersRepository repository) {
        this.repository = repository;
    }

    public List<User> findAll() {
        return repository.findAll();
    }

    public User findById(UUID id) {
        return repository.findById(id)
            .orElseThrow(() -> HttpStatusException.notFound("User " + id + " not found"));
    }
}
```

### Constructor injection rules

Black Marlin uses **constructor injection only**—no field injection or setter injection:

1. A provider class must have **exactly one `public` constructor**. If there are two or more public constructors, compilation fails with:
   ```text
   UsersService has 2 public constructors. Keep exactly one: Black Marlin injects through it.
   ```
2. Every constructor parameter must be available in the module: either listed in the module's `providers`, exported by an imported module, scoped to the module via `config`, or one of the built-in framework types.
3. Providers are singletons within the application's `Container` by default.

## Factory providers (`@Provides`)

Objects that require a fluent builder, third-party configuration, or conditional construction are created using a `static` `@Provides` method inside a `@Module` class (similar to NestJS factory providers):

```java
package com.example.database;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;

@Module(exports = Db.class)
public final class DatabaseModule {

    @Provides
    static Db db(Config config) {
        return Db.builder()
            .fromConfig(config, "db")
            .build();
    }
}
```

`@Provides` methods can themselves accept any injectable dependency (such as `Config`, `@Config` records, or other providers in the module) as parameters.

## Interface binding

You can inject an interface or superclass whenever **exactly one** available provider in scope implements or extends it. For example, in a hexagonal or ports-and-adapters architecture:

```java
public interface PaymentGateway {
    ChargeResult charge(Money amount);
}

@Injectable
public class StripeGateway implements PaymentGateway { ... }
```

If `UsersModule` (or `PaymentsModule`) lists `StripeGateway.class` in `providers`, any constructor asking for `PaymentGateway` automatically receives `StripeGateway`.

If **two or more** available providers implement `PaymentGateway`, the build fails rather than guessing:

```text
CheckoutService needs PaymentGateway, and StripeGateway and FakeGateway are all PaymentGateway.
Inject the one you want by its class, or keep one of them in providers.
```

## Built-in injectables

`Config`, `MarlinApp`, and `Container` are always registered in the container and available to inject in any module without importing anything:

| Type | Purpose |
| --- | --- |
| `Config` | Raw configuration access (`config.getString(...)`, `config.getInt(...)`, profiles) |
| `MarlinApp` | Programmatic access to routes, lifecycle hooks, or protocol registration |
| `Container` | The dependency container itself |

For type-safe configuration, prefer `@Config` records scoped to your module rather than injecting raw `Config`. See [Configuration](configuration.md).

## Lifecycle hooks (`Lifecycle`)

Providers that manage resources—connection pools, background workers, caches, or external clients—can implement `dev.blackmarlin.core.Lifecycle`:

```java
@Injectable
public class BrokerClient implements Lifecycle {

    @Override
    public void onStart() throws Exception {
        // Runs in registration order after the server starts listening
    }

    @Override
    public void onStop() throws Exception {
        // Runs in reverse registration order during graceful shutdown
    }
}
```

See [Health & graceful shutdown](../fundamentals/health-and-shutdown.md) for how `onStop()` integrates with request draining.

## Testing

A provider is a plain class, so a unit test can create it with `new` and pass fakes to its
constructor. To test it with the rest of the app, ask for it as a test parameter: `@MarlinTest`
passes the app's own instance. From the
[First steps](../introduction/first-steps/authentication-and-authorization.md) app, where a
bookmark belongs to its owner:

```java
package com.example.shelf.bookmarks.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.shelf.AppModule;
import com.example.shelf.bookmarks.exception.BookmarkNotFoundException;
import dev.blackmarlin.testing.MarlinTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class BookmarksServiceTest {

    @Test
    void anUnknownBookmarkIsNotFound(BookmarksService bookmarks) {
        var error = assertThrows(BookmarkNotFoundException.class, () -> bookmarks.findById("ada", UUID.randomUUID()));
        assertEquals(404, error.status());
    }
}
```

### Replacing a provider with a fake


Because every provider in `<Module>_Wiring.java` is registered through `c.provide(Type.class, () -> new Type(...))`, you can swap any provider—or its interface—with a fake in tests without reflection or mocking frameworks:

```java
try (TestApp app = TestApp.builder(AppModule.class)
        .override(PaymentGateway.class, new DecliningGateway())
        .start()) {
    // Requests hit DecliningGateway instead of StripeGateway
}
```

See [Compile-time wiring & DI](../fundamentals/compile-time-wiring.md) and [Testing guide](testing.md) for details.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `@Service`, `@Component` | `@Injectable()` | `@Injectable` |
| `@Bean` methods in a `@Configuration` class | A `useFactory` provider | A `@Provides static` method in a `@Module` |
| `@Autowired`, or a constructor | A constructor | A constructor, the only way |
| `@Primary`, `@Qualifier` | Injection tokens and `@Inject('TOKEN')` | Ask for the class you want; two candidates fail the build |
| `@PostConstruct`, `@PreDestroy`, `SmartLifecycle` | `onModuleInit`, `onModuleDestroy` | `Lifecycle`: `onStart`, `onStop` |
| `@MockBean` | `overrideProvider(X).useValue(fake)` | `TestApp.builder(...).override(X.class, fake)` |

## When it fails

The dependency graph is checked while the code compiles. Each message names the class that
asked, the module it's in and the change to make.

**Nothing in the module provides it.** Add it to `providers`, or import a module that exports
it:

```text
BookmarksService.java:15: error: BookmarksService needs BookmarksRepository, but
  BookmarksModule doesn't provide it and none of its imports export it. Add
  BookmarksRepository to providers, or import a module that exports it.
```

**Another module exports it, but this module doesn't import that module:**

```text
HelloController.java:14: error: HelloController needs BookmarksService, but HelloModule
  doesn't provide it and none of its imports export it. Import BookmarksModule, which
  exports it, into HelloModule.
```

**The module that provides it keeps it private.** A provider is private to its module until the
module lists it in `exports`:

```text
HelloController.java:14: error: HelloController needs BookmarksService, but HelloModule
  doesn't provide it and none of its imports export it. BookmarksModule provides
  BookmarksService but keeps it private: add BookmarksService to BookmarksModule's
  exports.
```

**Two providers need each other.** Move what they share into a third provider that both use:

```text
Clock.java:6: error: Dependency cycle: Clock -> Greeter -> Clock. Break it by moving
  shared logic into a third provider.
```

**A provider has more than one public constructor:**

```text
BookmarksService.java:15: error: BookmarksService has 2 public constructors. Keep exactly
  one: Black Marlin injects through it.
```

Two providers that implement the same interface fail the build when something asks for the
interface; see [Interface binding](#interface-binding).

## Related pages

- [Modules](modules.md): `providers`, `exports` and `imports`
- [Compile-time wiring](../fundamentals/compile-time-wiring.md): the wiring the processor writes
- [Configuration](configuration.md): `@Config` records, injected like providers
- [Testing](testing.md): replacing providers with fakes
- [Health and shutdown](../fundamentals/health-and-shutdown.md): what `Lifecycle.onStop` takes part in
