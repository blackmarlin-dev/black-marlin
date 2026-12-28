---
title: Coming from Spring Boot
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Coming from Spring Boot

Most of what you know carries over: Java, Gradle, controllers and services, constructor
injection, `application.yml` with profiles, Flyway, Testcontainers. What changes is *when* things
happen. Spring finds your classes, reads their annotations and builds proxies while the app
starts. Black Marlin does that work in the compiler: an annotation processor writes plain Java
that creates every object and registers every route, and the app runs that code.

So a missing bean, a route nobody may call, a query naming a column that doesn't exist, or a
module reaching into another's internals is a build error with the fix in its message, not a
start-up failure or a 500.

## The same endpoint

<Tabs groupId="coming-from">
<TabItem value="spring" label="Spring Boot">

```java
@RestController
@RequestMapping("/orders")
public class OrderController {

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @GetMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    public Order findOne(@PathVariable UUID id, @AuthenticationPrincipal Jwt caller) {
        return orders.find(caller.getSubject(), id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('CLERK')")
    public Order create(@Valid @RequestBody CreateOrder request) {
        return orders.create(request);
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
    @Authenticated
    public Order findOne(@Param UUID id, @CurrentUser Principal caller) {
        return orders.find(caller.subject(), id);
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

The controller isn't found by scanning. A module lists it, and the root module imports that
module:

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

Modules are the one idea Spring doesn't have. Each owns its providers; another module can inject
only what a module `exports`. It keeps a growing codebase in parts that can be read, tested and
moved one at a time. See [Modules](../overview/modules.md).

## Names

| Spring Boot | Black Marlin | Notes |
| --- | --- | --- |
| `@SpringBootApplication` and `SpringApplication.run` | `Marlin.create(AppModule.class, args).listen()` | |
| Component scanning | `@Module(controllers = ..., providers = ...)` | Nothing is scanned |
| `@Service`, `@Component` | `@Injectable` | |
| `@Bean` methods in a `@Configuration` | `@Provides static` methods in a `@Module` | |
| `@Autowired` | Constructor parameters | The only way to inject |
| `@RestController`, `@RequestMapping` | `@Controller("/path")` | |
| `@GetMapping`, `@PostMapping`, ... | `@Get`, `@Post`, `@Put`, `@Patch`, `@Delete` | |
| `@PathVariable`, `@RequestParam`, `@RequestHeader`, `@RequestBody` | `@Param`, `@Query`, `@Header`, `@Body` | |
| `@ResponseStatus` | `@Status` | |
| `ResponseEntity<T>` | [`Response<T>`](../overview/controllers.md#choosing-the-status-as-the-route-runs) | The body's type stays in OpenAPI; `@Status({200, 202})` lists what it answers |
| `@Valid` with Bean Validation | Constraints on records, always checked | `@NotBlank`, `@Size`, `@Email`, ... |
| `@ControllerAdvice`, `@ExceptionHandler` | `ErrorMapper`, `@ErrorStatus` | Errors are RFC 9457 problems |
| `HandlerMethodArgumentResolver` | `@ParamSource` | |
| Filters, `HandlerInterceptor` | [Middleware](../overview/middleware.md), [guards](../overview/guards.md), [interceptors](../overview/interceptors.md) | |
| `@Value`, `@ConfigurationProperties` | `@Config("prefix")` records | Checked at start-up |
| `spring.profiles.active` | `--profile=dev`, `MARLIN_PROFILE` | `application-<profile>.yml` as in Spring |
| `@Transactional` | `@Transactional` | |
| `@Scheduled(cron = ...)` | `@Cron("...")`, `@Every("5m")` | With `marlin add locks`, one instance runs each job |
| `@Cacheable`, `@CacheEvict` | `@Cached`, `@CacheEvict` | |
| `@KafkaListener` | `@Consumer` | |
| `RestClient`, `@FeignClient` | `@HttpClient` interfaces | Implemented at build time |
| Lombok `@Builder`, `@With` | Records, with Marlin's `@Builder` and `@With` | Written as source, no agent |
| MapStruct or ModelMapper | A `@Mapper` interface | [Mappers](../techniques/mappers.md): an unfilled field fails the build |
| `@SpringBootTest(webEnvironment = RANDOM_PORT)` | `@MarlinTest(AppModule.class)` | |
| `MockMvc`, `TestRestTemplate` | `TestClient` | Real HTTP |
| `@MockBean` | `TestApp.builder(...).override(Type.class, fake)` | No mocking framework needed |
| Actuator health | `/health/live`, `/health/ready` | `marlin add ops` for more |

## Security

Spring Security is a filter chain you configure. Black Marlin puts the rule on each route, and a
route without one doesn't compile:

| Spring Security | Black Marlin |
| --- | --- |
| `permitAll()` | `@Public` |
| `authenticated()`, `@PreAuthorize("isAuthenticated()")` | `@Authenticated` |
| `hasRole('ADMIN')` | `@Roles("ADMIN")` |
| `hasAuthority('orders:refund')` | `@Permission("orders:refund")` |
| `oauth2ResourceServer().jwt()` | `marlin add security`: `JwtAuthenticator`, from `auth.issuer-uri` or `auth.jwt-secret` |
| `@AuthenticationPrincipal` | `@CurrentUser Principal` |
| Your own user tables and `UserDetailsService` | `marlin add accounts` |

`marlin routes` prints who may call every route, and `marlin security` fails CI when a route
became more open than `access.lock.json` records. See [Access rules](../security/access-rules.md).

## Data

There's no JPA. An entity is a record mapped to a table; a repository is an interface whose
implementation is written at build time, one SQL statement per method:

```java
@Table("orders")
public record Order(@Id UUID id, String customerId, Status status, @Version long version,
                    @CreatedAt Instant createdAt) {
}

@Repository
public interface OrdersRepository extends CrudRepository<Order, UUID> {

    List<Order> findByCustomerIdAndStatus(String customerId, Status status, Sort sort);

    @Query("status = :status and created_at < :before")
    List<Order> stale(Status status, Instant before);
}
```

- **No sessions, no lazy loading, no dirty checking.** `insert` and `update` are explicit; there's
  no `save` that guesses. Related rows are loaded when you ask, with
  [relations](../data/relations.md).
- **Checked at build time.** With `marlin db sync`, the build compares records and `@Query` SQL
  with the schema your migrations create, the way `ddl-auto=validate` does at start-up.
- **SQL when you want it.** `Db` runs any statement with parameters; see [SQL](../data/sql.md).

## What you'll miss, and what you won't

- **The ecosystem.** Spring has a library for everything. Marlin has
  [batteries](../techniques/scheduler.md) for the common needs (queues, mail, files, Kafka, gRPC,
  webhooks, flags), and plain Java libraries work as they are: give one a `@Provides` method.
- **Reflection-based libraries** that expect to scan your classes or create proxies won't find
  anything to hook into. Libraries you call work as in any Java app.
- **Start-up work.** The wiring is code, so there's no classpath scan or proxy generation when the
  app starts, and the same code builds as a [native image](../deployment/native-and-aot.md), with
  the configuration it needs written by the processor.
- **Stack traces** go through your code and the generated wiring, which you can open and read,
  not through proxies.

## Next

[First steps](first-steps/index.md) builds a whole app in six parts. If you'd rather start from
the pieces: [Controllers](../overview/controllers.md), [Providers](../overview/providers.md),
[Modules](../overview/modules.md) and [Compile-time wiring](../fundamentals/compile-time-wiring.md).
