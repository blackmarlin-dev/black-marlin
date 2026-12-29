---
title: Coming from NestJS
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Coming from NestJS

Black Marlin follows NestJS's design on purpose: modules that import and export, controllers,
injectable providers, guards, interceptors and middleware, with a CLI that generates them. If you
know where things go in a Nest app, you know where they go here.

The difference is when the wiring happens. Nest reads decorator metadata with
`reflect-metadata` while the app starts. Marlin's annotation processor reads the annotations
while the code compiles and writes plain Java that creates each provider and registers each
route. A provider a module can't reach, a circular import or a route that doesn't say who may
call it fails the build, with the fix in the message.

## The same feature

<Tabs groupId="coming-from">
<TabItem value="nest" label="NestJS">

```ts
@Controller('cats')
export class CatsController {
  constructor(private readonly cats: CatsService) {}

  @Get(':id')
  findOne(@Param('id', ParseUUIDPipe) id: string): Promise<Cat> {
    return this.cats.findOne(id);
  }

  @Post()
  @HttpCode(201)
  @UseGuards(AuthGuard('jwt'))
  create(@Body() dto: CreateCatDto): Promise<Cat> {
    return this.cats.create(dto);
  }
}

@Module({
  imports: [DatabaseModule],
  controllers: [CatsController],
  providers: [CatsService],
  exports: [CatsService],
})
export class CatsModule {}
```

</TabItem>
<TabItem value="marlin" label="Black Marlin">

```java
@Controller("/cats")
public class CatsController {

    private final CatsService cats;

    public CatsController(CatsService cats) {
        this.cats = cats;
    }

    @Get("/{id}")
    @Public
    public Cat findOne(@Param UUID id) {
        return cats.findOne(id);
    }

    @Post
    @Status(201)
    @Authenticated
    public Cat create(@Body CreateCat request) {
        return cats.create(request);
    }
}

@Module(
    imports = DatabaseModule.class,
    controllers = CatsController.class,
    providers = CatsService.class,
    exports = CatsService.class
)
public final class CatsModule {
}
```

</TabItem>
</Tabs>

`@Param UUID id` converts and checks the id, as `ParseUUIDPipe` does: a value that isn't a UUID
answers 400. The `DatabaseModule` here is what `marlin add postgres` writes.

## Names

| NestJS | Black Marlin | Notes |
| --- | --- | --- |
| `NestFactory.create(AppModule)` | `Marlin.create(AppModule.class, args).listen()` | |
| `@Module({ imports, controllers, providers, exports })` | `@Module(imports = ..., ...)` | Same rules: only exports are visible |
| `@Global()` | `@Global` | Imported once, by the root module |
| `@Injectable()` | `@Injectable` | |
| `useFactory` providers | `@Provides static` methods in the module | |
| `@Controller('cats')`, `@Get(':id')` | `@Controller("/cats")`, `@Get("/{id}")` | |
| `@Param`, `@Query`, `@Headers`, `@Body` | `@Param`, `@Query`, `@Header`, `@Body` | |
| `@HttpCode(201)` | `@Status(201)` | |
| `@Res({ passthrough: true })` to set the status or headers | [`Response<T>`](../overview/controllers.md#choosing-the-status-as-the-route-runs) | `Response.accepted(body)`, `.header(...)` |
| DTO classes with class-validator | Records with constraints | Always validated; no `ValidationPipe` to set up |
| Pipes | Typed parameters and constraints; `@ParamSource` for your own | |
| Custom parameter decorators (`@User()`) | `@ParamSource`; `@CurrentUser` is built in | |
| Guards (`CanActivate`) | `Guard` with `canActivate(Context)`, `@UseGuards` | |
| Interceptors | `Interceptor`, `@UseInterceptors` | |
| `NestMiddleware` | `Middleware`: `(ctx, next) -> ...` | |
| Exception filters | `ErrorMapper` | |
| `HttpException`, `NotFoundException` | `HttpStatusException` | Errors are RFC 9457 problems |
| `ConfigModule`, `ConfigService` | `@Config("prefix")` records, `application.yml`, `.env` | Typed and checked |
| `ConfigModule.forFeature` | A module's `config = ...` | |
| `OnModuleInit`, `OnApplicationShutdown` | `Lifecycle`: `onStart()`, `onStop()` | |
| `@nestjs/schedule`: `@Cron`, `@Interval` | `@Cron`, `@Every("5m")` | |
| BullMQ `@Processor` | `@Worker("queue")` | `marlin add queue` |
| `@nestjs/event-emitter`: `@OnEvent` | `AppEvents.emit`, `@OnEvent` on records | `marlin add events`; [in-process events](../techniques/events.md) |
| class-transformer `plainToInstance` | A `@Mapper` interface | [Mappers](../techniques/mappers.md), checked when you build |
| `@nestjs/cache-manager` | `@Cached`, `@CacheEvict` | |
| `@nestjs/throttler` | `@RateLimit` | |
| `@nestjs/swagger` | OpenAPI from the routes, Swagger UI at `/docs` | No decorators to add |
| TypeORM or Prisma | `marlin-data`: `@Table` records, repositories, Flyway | |
| TypeORM's `createQueryBuilder("user")` | The same, on every repository | [Query builder (TypeORM syntax)](../data/query-builder.md) |
| Mongoose | `marlin-mongo`: `@Document` records | |
| `@WebSocketGateway`, `@SubscribeMessage('say')` | `@Socket("/chat")`, `@OnMessage("say")` | `marlin add websockets`; [WebSockets](../techniques/websockets.md) |
| Microservices: Kafka, gRPC | `@Consumer` with `marlin add kafka`; `marlin add grpc` | |
| `nest new`, `nest g resource` | `marlin new`, `marlin g res` | |
| `nest start --watch` | `marlin dev` | |
| `Test.createTestingModule`, supertest | `@MarlinTest`, `TestClient` | |
| `.overrideProvider(X).useValue(fake)` | `TestApp.builder(...).override(X.class, fake)` | |

## Two rules Nest doesn't have

- **Routes are denied by default.** Every route says who may call it: `@Public`, `@Authenticated`,
  `@Roles(...)` or `@Permission(...)`. A route that says nothing doesn't compile, so a forgotten
  guard can't ship. `@Authenticated` on the root module makes signed-in callers the default.
- **The wiring is code you can read.** For each module the processor writes a `CatsModule_Wiring`
  class. When something isn't injected the way you expect, open it; there's no container to
  inspect at runtime.

## Java, for a TypeScript developer

- **No `async`/`await`.** Each request runs on its own virtual thread, so a handler calls the
  database and other services as plain blocking code, and the thread waits cheaply. There are no
  promises to forget to await.
- **Records instead of DTO classes and interfaces.** `record CreateCat(String name, int age) {}`
  is a type, a constructor and the JSON shape at once. Records can't be changed after they're
  made; `withName(...)` methods, or Marlin's [`@With`](../fundamentals/builders-and-withers.md),
  return copies.
- **`null` instead of `undefined`.** A missing JSON field arrives as `null`. `Optional<T>` says a
  value may be absent where it's returned.
- **Gradle instead of npm.** `build.gradle.kts` is the `package.json`, Maven Central is the
  registry, and `./gradlew` pins the build tool like the `packageManager` field.
  [Getting started](getting-started.md#install-java) maps the rest of the tooling.
- **Packages are folders.** `com.example.shop.cats` is `src/main/java/com/example/shop/cats/`,
  and each public class has a file of its own.

## Not here yet

- **The Express style**, routes in one file without modules, is planned.
- **`forRoot()` and `forFeature()` dynamic modules** aren't part of the design. A battery adds its
  module with `marlin add`, configured from `application.yml`.

## Next

[First steps](first-steps/index.md) builds a whole app in six parts, with NestJS boxes along the
way. For the pieces one at a time: [Modules](../overview/modules.md),
[Providers](../overview/providers.md), [Guards](../overview/guards.md) and the
[TypeScript client](../apis/typescript-client.md) your frontend can use.
