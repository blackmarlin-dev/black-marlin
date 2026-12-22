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

For type-safe configuration, prefer `@Config` records scoped to your module rather than injecting raw `Config`. See [Configuration](../guides/configuration.md).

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

See [Health & graceful shutdown](../guides/health-and-shutdown.md) for how `onStop()` integrates with request draining.

## Overriding providers in tests

Because every provider in `<Module>_Wiring.java` is registered through `c.provide(Type.class, () -> new Type(...))`, you can swap any provider—or its interface—with a fake in tests without reflection or mocking frameworks:

```java
try (TestApp app = TestApp.builder(AppModule.class)
        .override(PaymentGateway.class, new DecliningGateway())
        .start()) {
    // Requests hit DecliningGateway instead of StripeGateway
}
```

See [Compile-time wiring & DI](../architecture/compile-time-wiring.md) and [Testing guide](../guides/testing.md) for details.
