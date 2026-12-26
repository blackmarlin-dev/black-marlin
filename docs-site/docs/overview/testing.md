---
title: Testing
---

# Testing

`marlin-testing` starts your app on a free port with the `test` profile and gives you an HTTP
client for it. Tests call the real routes, guards, validation and providers.

## @MarlinTest

```java
@MarlinTest(AppModule.class)
class PaymentsControllerTest {

    @Test
    void createsPayments(TestClient client, PaymentsRepository repository) {
        var created = client.post("/payments", Map.of("name", "First"));
        assertEquals(201, created.status());
        assertTrue(repository.findById(created.json(Payment.class).id()).isPresent());
    }

    @Test
    void rejectsAMissingName(TestClient client) {
        assertEquals(400, client.post("/payments", Map.of()).status());
    }
}
```

The app starts once for the class and stops after it. Test methods ask for what they need as
parameters:

| Parameter | What you get |
| --- | --- |
| `TestClient` | An HTTP client for the app: `get`, `post`, `put`, `delete`, `withHeader`, and `postForm` for forms with files (`TestClient.file(name, type, bytes)`) |
| `TestApp` | The started app: `client()`, `get(Type.class)`, `app()` |
| Any provider | The app's own instance, by its class or by an interface exactly one provider implements |
| `MarlinApp`, `Config` | The app and its effective config |

Tests in the class, and in its `@Nested` classes, share the app. State carries over between them:
rows in a database, entries in an in-memory repository. Write each test so it doesn't depend on
running alone, for example by creating its own data.

Options:

```java
@MarlinTest(value = AppModule.class, profiles = "local", properties = "payments.currency=EUR")
```

To have these written for you, run `marlin g test c PaymentsController` (or `s` for a service,
`res` for a whole module). It writes a success test, a 400 test for each constraint, and 401 and
403 tests for every route, and adds only the tests a class doesn't have yet. See
[writing tests](../cli/overview.md#writing-tests).

## Slices

Name a feature module instead of `AppModule` to start only that module and the modules it
imports:

```java
@MarlinTest(PaymentsModule.class)
class PaymentsSliceTest { ... }
```

A slice starts faster and shows that the module's imports are complete. Main's setup, such as
`globalPrefix` or middleware added with `.use(...)`, isn't applied in tests, since tests start
from the module rather than from `Main`.

## Main's setup in tests

Tests start from a module, so what `Main` adds after `Marlin.create(...)` (middleware,
interceptors for every route, a global prefix) isn't there. Add it with `configure`, which runs
on the app before it starts listening:

```java
try (TestApp app = TestApp.builder(AppModule.class)
        .configure(marlin -> marlin.use(new RequestIdMiddleware()))
        .start()) {
    assertEquals("abc", app.client().withHeader("X-Request-Id", "abc").get("/hello")
        .header("X-Request-Id").orElseThrow());
}
```

## Replacing providers

Use the builder to swap a provider for a fake, set config or add profiles:

```java
@Test
void declinedCardsAreReported() {
    try (TestApp app = TestApp.builder(AppModule.class)
            .override(PaymentsGateway.class, new DecliningGateway())
            .property("payments.currency", "EUR")
            .start()) {
        var response = app.client().post("/payments", Map.of("name", "First"));
        assertEquals(402, response.status());
    }
}
```

The override is used wherever the type is provided or injected, and the real provider isn't
created. Override either the class listed in a module's `providers`, or an interface it's
injected as: in a hexagonal project, `override(PaymentsRepository.class, fake)` replaces the
adapter for every service that asks for the port. An override that nothing uses fails the test,
since it usually means the type is wrong (see [When it fails](#when-it-fails)).

The generated wiring makes this possible without proxies: every provider is created through
`c.provide(Type.class, () -> new Type(...))`, which returns the override when there is one.

To test code that calls another service, point its client at a stand-in instead:
[`StubServer`](../techniques/http-client.md#testing) for HTTP clients and
[`StubGrpc`](../microservices/grpc.md#testing-calls-to-other-services) for gRPC clients.

## A database in tests

With `marlin add postgres`, tests also get `marlin-testcontainers`. When the first test app
starts, it starts Postgres in Docker. It points `db.url`, `db.user` and `db.password` at it, and
Flyway migrates it as in production. One container serves the whole test run and is removed
afterwards.

```text
16:16:25.693  INFO    marlin.testing            Started Postgres for tests (postgres:17-alpine) in 1821 ms
```

It needs Docker or a compatible runtime. Colima, OrbStack and Rancher Desktop work too: the Docker
context selected with `docker context use` is found when `DOCKER_HOST` isn't set. Settings, in
`application-test.yml`:

```yaml
marlin:
  test:
    postgres:
      enabled: true                # false to test without a database
      image: postgres:17-alpine
      datasource: db               # the prefix of your database config
```

To test without Docker, set `enabled: false` and `marlin.flyway.enabled: false`.

Your own test resources (a fake payment server, a message broker) implement `TestResource`, and
are registered in `META-INF/services/dev.blackmarlin.testing.TestResource` on the test
classpath. `start(config)` returns the config the app needs to reach the resource.

## Event streams

`client.events(path)` opens a route's [server-sent events](../techniques/server-sent-events.md#in-tests), and
`next()` waits for each one.

## Without JUnit's extension

`TestApp.start(AppModule.class)` starts an app directly; close it with try-with-resources:

```java
try (TestApp app = TestApp.start(AppModule.class)) {
    assertEquals(200, app.client().get("/hello").status());
}
```

Agents are tested with `FakeChatModel`, which scripts model replies and records requests (see
[Agentic](../ai/agentic.md)).

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `@SpringBootTest(webEnvironment = RANDOM_PORT)` | `Test.createTestingModule({ imports: [AppModule] })` | `@MarlinTest(AppModule.class)` |
| `TestRestTemplate`, `MockMvc` | supertest: `request(app.getHttpServer())` | `TestClient` |
| `@MockBean` | `.overrideProvider(X).useValue(fake)` | `TestApp.builder(...).override(X.class, fake)` |
| `@WebMvcTest(OrdersController.class)` | A testing module with only some providers | `@MarlinTest(OrdersModule.class)`, a [slice](#slices) |
| `@WithMockUser(roles = "ADMIN")` | A signed test token | `client.as(TestUser.of("ada").roles("ADMIN"))` |
| `@Testcontainers` with `@ServiceConnection` | Set up by hand | Automatic with `marlin add postgres` |
| `@TestPropertySource(properties = ...)` | `ConfigModule` with test values | `@MarlinTest(properties = ...)` |

## When it fails

**An override that nothing uses** fails the test, since the type is usually wrong:

```text
Nothing in AppModule's modules is PaymentGateway, so the override was never used. Override
the class listed in a module's providers, or the interface it's injected as.
```

## Related pages

- [Controllers](controllers.md#testing), [guards](guards.md#testing) and
  [validation](validation-and-binding.md#testing): tests for each
- [HTTP client](../techniques/http-client.md#testing): `StubServer` for services the app calls
- [gRPC](../microservices/grpc.md#testing-calls-to-other-services): `StubGrpc`
- [CLI](../cli/overview.md#writing-tests): `marlin g test`
