---
title: Coming from Quarkus
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Coming from Quarkus

You already like the idea: move work from start-up to build time, keep the
app small, and make mistakes fail early. Black Marlin takes the same bet and
goes one step further. Quarkus still discovers beans and routes from the
class path at build time; Marlin asks you to list them in a `@Module`, and an
annotation processor writes plain Java that creates every object and
registers every route. There is no CDI container and no class-path scan,
at build time or at run time.

So a missing provider, a route nobody may call, or a query naming a column
that doesn't exist is a build error with the fix in its message, not a
start-up failure or a 500.

## The same endpoint

<Tabs groupId="coming-from">
<TabItem value="quarkus" label="Quarkus">

```java
@Path("/orders")
public class OrderResource {

    @Inject
    OrderService orders;

    @GET
    @Path("/{id}")
    @RolesAllowed("clerk")
    public Order findOne(@PathParam("id") UUID id) {
        return orders.find(id);
    }

    @POST
    @RolesAllowed("clerk")
    public Response create(@Valid CreateOrder request) {
        return Response.status(201).entity(orders.create(request)).build();
    }
}
```

</TabItem>
<TabItem value="marlin" label="Black Marlin">

```java
@Controller("/orders")
public class OrdersController {

    private final OrdersService orders;

    public OrdersController(OrdersService orders) {
        this.orders = orders;
    }

    @Get("/{id}")
    @Roles("CLERK")
    public Order findOne(@Param UUID id) {
        return orders.find(id);
    }

    @Post
    @Status(201)
    @Roles("CLERK")
    public Order create(@Body CreateOrder request) {
        return orders.create(request);
    }
}
```

</TabItem>
</Tabs>

The controller isn't found by scanning. A module lists it, and the root
module imports that module:

```java
@Module(
    imports = DatabaseModule.class,
    controllers = OrdersController.class,
    providers = {OrdersService.class, OrdersRepository.class},
    exports = OrdersService.class
)
public final class OrdersModule {
}
```

Modules are the one idea Quarkus doesn't have. Each owns its providers;
another module can inject only what a module `exports`. It keeps a growing
codebase in parts that can be read, tested and moved one at a time. See
[Modules](../overview/modules.md).

## Names

| Quarkus | Black Marlin | Notes |
| --- | --- | --- |
| `@QuarkusMain`, `Quarkus.run` | `Marlin.create(AppModule.class, args).listen()` | |
| CDI beans (`@ApplicationScoped`, `@Inject`) | Providers in a `@Module` | Nothing is scanned |
| `@Produces` methods | `@Provides static` methods in a `@Module` | |
| Field and constructor injection | Constructor parameters | The only way to inject |
| `@Path` on a resource class | `@Controller("/path")` | |
| `@GET`, `@POST`, ... | `@Get`, `@Post`, `@Put`, `@Patch`, `@Delete` | |
| `@PathParam`, `@QueryParam`, `@HeaderParam` | `@Param`, `@Query`, `@Header` | |
| Request body parameter | `@Body` | |
| `Response.status(201)` | `@Status(201)` | |
| `@Valid` with Bean Validation | Constraints on records, always checked | `@NotBlank`, `@Size`, `@Email`, ... |
| `ExceptionMapper` | `ErrorMapper`, `@ErrorStatus` | Errors are RFC 9457 problems |
| `ContainerRequestFilter` | [Middleware](../overview/middleware.md), [guards](../overview/guards.md), [interceptors](../overview/interceptors.md) | |
| `@ConfigProperty`, `@ConfigMapping` | `@Config("prefix")` records | Checked at start-up |
| `application.properties` | `application.yml` | |
| `%dev.` / `%prod.` profile keys | `application-dev.yml`, `--profile=dev`, `MARLIN_PROFILE` | One file per profile |
| `@Transactional` | `@Transactional` | |
| `@Scheduled(cron = ...)` | `@Cron("...")`, `@Every("5m")` | With `marlin add locks`, one instance runs each job |
| `@CacheResult`, `@CacheInvalidate` | `@Cached`, `@CacheEvict` | |
| `@Incoming` / `@Outgoing` (Reactive Messaging) | `@Consumer` | |
| `@RegisterRestClient` interfaces | `@HttpClient` interfaces | Implemented at build time |
| `@QuarkusTest` | `@MarlinTest(AppModule.class)` | |
| RestAssured `given()` | `TestClient` | Real HTTP |
| `@InjectMock` | `TestApp.builder(...).override(Type.class, fake)` | No mocking framework needed |
| SmallRye Health (`/q/health`) | `/health/live`, `/health/ready` | `marlin add ops` for more |

## Security

Quarkus puts the rule on the endpoint with `@RolesAllowed`, and so does
Marlin — except a route without a rule doesn't compile:

| Quarkus | Black Marlin |
| --- | --- |
| `@PermitAll` | `@Public` |
| `@Authenticated` | `@Authenticated` |
| `@RolesAllowed("admin")` | `@Roles("ADMIN")` |
| `@PermissionsAllowed("orders:refund")` | `@Permission("orders:refund")` |
| SmallRye JWT (`mp.jwt.verify.*`) | `marlin add security`: `JwtAuthenticator`, from `auth.issuer-uri` or `auth.jwt-secret` |
| `@Context SecurityContext`, `JsonWebToken` | `@CurrentUser Principal` |
| Your own user tables and `JpaIdentityProvider` | `marlin add accounts` |

`marlin routes` prints who may call every route, and `marlin security`
fails CI when a route became more open than `access.lock.json` records.
See [Access rules](../security/access-rules.md).

## Data

There's no JPA and no Panache. An entity is a record mapped to a table; a
repository is an interface whose implementation is written at build time,
one SQL statement per method:

```java
@Table("orders")
public record Order(@Id UUID id, String customerId, Status status,
                    @Version long version, @CreatedAt Instant createdAt) {
}

@Repository
public interface OrdersRepository extends CrudRepository<Order, UUID> {

    List<Order> findByCustomerIdAndStatus(String customerId, Status status,
                                          Sort sort);

    @Query("status = :status and created_at < :before")
    List<Order> stale(Status status, Instant before);
}
```

- **No sessions, no lazy loading, no dirty checking.** `insert` and
  `update` are explicit; there's no `persist` that guesses. Related rows
  are loaded when you ask, with [relations](../data/relations.md).
- **Checked at build time.** With `marlin db sync`, the build compares
  records and `@Query` SQL with the schema your migrations create, the way
  `quarkus.hibernate-orm.database.generation=validate` does at start-up.
- **SQL when you want it.** `Db` runs any statement with parameters; see
  [SQL](../data/sql.md).

## Dev mode

`quarkus:dev` becomes `marlin dev`: it builds the app, runs it with the
`dev` profile and restarts it when a file changes. What Quarkus calls Dev
Services — a database or broker started for you in dev — Marlin leaves to
Docker Compose: `docker compose up -d postgres redis`, then `marlin dev`
reaches them by name. The Dev UI's job is split between the terminal keys
in `marlin dev` (`o` opens the Dev UI, `d` the API docs) and the contract
the app serves under `/_marlin`, such as `/_marlin/client.json` for the
TypeScript client. See [Dev mode](../fundamentals/dev-mode.md).

## What you'll miss, and what you won't

- **The extension ecosystem.** Quarkus has an extension for everything.
  Marlin has [batteries](../techniques/scheduler.md) for the common needs
  (queues, mail, files, Kafka, gRPC, webhooks, flags), and plain Java
  libraries work as they are: give one a `@Provides` method.
- **Reflection-based libraries** that expect to scan your classes or
  create proxies won't find anything to hook into. Libraries you call work
  as in any Java app.
- **Native image** works the same way it does in Quarkus, and for the same
  reason: the wiring is code, so there's no class-path scan or proxy
  generation when the app starts, and the configuration a native image
  needs is written by the processor.
- **Stack traces** go through your code and the generated wiring, which
  you can open and read, not through proxies.

## Next

[First steps](first-steps/index.md) builds a whole app in six parts. If
you'd rather start from the pieces: [Controllers](../overview/controllers.md),
[Providers](../overview/providers.md), [Modules](../overview/modules.md)
and [Compile-time wiring](../fundamentals/compile-time-wiring.md).
