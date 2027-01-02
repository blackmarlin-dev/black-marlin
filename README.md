<p align="center">
  <img src="docs/brand/marlin-leap.svg" alt="Black Marlin" width="180">
</p>

<h1 align="center">Black Marlin</h1>

<p align="center"><b>Express-simple to start, structured when you grow. Wiring you can read. A CLI that knows your app.</b></p>

Black Marlin (Marlin for short) is a Java 25 backend framework. Apps are organised the NestJS way
(modules, controllers, providers, guards), and an annotation processor turns them into plain,
readable Java at compile time: no runtime proxies, no classpath scanning, no reflection in the
wiring. The `marlin` CLI creates, generates, runs and explains apps, and serves the same commands to
AI coding agents over MCP. Apps can run AI agents of their own with `marlin-ai`.

> **Status: 0.1 skeleton.** The NestJS style, core runtime, processor, compile-time validation,
> `async`/`await` on virtual threads, interceptors, `@Idempotent` routes, `@Transactional`, the
> Helidon and JDK engines, config profiles with `.env` and typed `@Config` records with `Live` values reloaded while the app runs, secrets encrypted in git or read from mounted files, Vault, AWS Secrets Manager or Google Secret Manager, credentials rotated without a restart, `marlin config check --strict` before a deploy, text or JSON logs, health endpoints, graceful shutdown,
> Flyway migrations, OpenAPI with bundled Swagger UI, the Dev UI, `@MarlinTest` with provider
> overrides and Postgres in Docker for tests, JDBC, deny-by-default access (roles, permissions, groups, typed rules,
> roles in the database, generated access tests, `marlin security diff`), JWT sign-in (OIDC, JWKS, RS256/ES256, HS256), hashed API keys, accounts (Argon2id passwords, rotating refresh tokens, lockout, cookie sessions with CSRF, second factors with TOTP, recovery codes and email/SMS codes, `@SecondFactor` step-up, sign-in with Google, Microsoft, GitLab, GitHub or any OIDC provider), OAuth2 client credentials for calls between services, CORS, `@RateLimit`, security headers, trusted proxies, Redis for state shared by instances,
> the compile-time data layer (with `@Encrypt` columns), `@Mask` on response values, `@Cached` method results, generated HTTP clients, scheduled jobs, background job queues (Postgres, Redis or memory), streamed downloads and `@Form` uploads, file storage (disk, S3 or memory, with signed links), server-rendered pages (jte or Handlebars templates), email (SMTP, queued with retries, previewed in the Dev UI), metrics with a production ops view, JFR profiles and thread dumps, Prometheus and OpenTelemetry export, Docker/Kubernetes/CI files, `marlin-ai` and the CLI work. The Express
> style, live in-JVM reload, Dev Services and native builds are next. See the [vision](docs/01-vision.md).

## Install

```bash
brew install blackmarlin-dev/tap/marlin                 # macOS and Linux
curl -fsSL https://blackmarlin.dev/install.sh | sh  # or this, which checks the download's checksum
marlin new payment-service && cd payment-service && marlin dev
```

You need JDK 25. Apps get the framework (`dev.blackmarlin:*`) from Maven Central. Windows
binaries and every other way to install are in [getting started](https://docs.blackmarlin.dev/introduction/getting-started).

## A module

```java
@Module(imports = AuthModule.class, controllers = UsersController.class,
        providers = {UsersService.class, UsersRepository.class}, exports = UsersService.class)
public final class UsersModule {}

@Controller("/users")
@Public                     // routes are denied by default; each says who may call it
public class UsersController {
    private final UsersService users;

    public UsersController(UsersService users) {
        this.users = users;
    }

    @Get("/{id}")
    public User findOne(@Param UUID id) {
        return users.findById(id);
    }

    @Post
    @Status(201)
    @Roles("SERVICE")
    public User create(@Body CreateUserRequest request) {
        return users.create(request);
    }
}

public final class Main {
    void main(String[] args) {
        Marlin.create(AppModule.class, args)
            .globalPrefix("/api")
            .use(Middlewares.requestLogger())
            .listen();
    }
}
```

The processor writes `UsersModule_Wiring.java`, ordinary Java you can open and step through, and
fails the build with a message that names the fix when a provider is missing, a dependency isn't
exported, there's a cycle, or a `@Param` doesn't match the path.

## The CLI

```bash
marlin new payment-service --db postgres --features security,ai
cd payment-service && marlin dev
marlin g res payments              # module, controller, service, repository, DTOs, migration, test
                                   # in payments/controller/, service/, ... (--arch on marlin new picks the layout)
marlin g s ledger -p payments      # into the nearest "payments" folder, registered in its module
marlin routes                      # every route, who may call it, handler and guards
marlin security diff --against main # fails when a route became more open than access.lock.json
marlin explain payments            # what a module owns, exports, imports and serves
marlin ops profile --url https://payments.example.com  # a 30 s profile from production
marlin mcp                         # the same tools for Claude Code, Cursor and other agents
```

Using Claude Code? The Marlin skill teaches it the framework's rules and commands, and starts
`marlin mcp` for you:

```bash
claude plugin marketplace add blackmarlin-dev/skills
claude plugin install marlin@blackmarlin
```

## Repository

| Folder | Contents |
| --- | --- |
| [`framework/`](framework) | Java modules: `marlin-core`, `-annotations`, `-processor`, `-logging`, `-style-modules`, `-style-express` (planned), `-server-jdk`, `-data`, `-security`, `-openapi`, `-dev`, `-testing`, `-ai`, `-bom` |
| [`examples/`](examples) | `hello-modules` (REST API, guard, profiles) and `support-agent` (AI agent with tools and an MCP server) |
| [`cli/`](cli) | The `marlin` CLI in Rust |
| [`docs-site/`](docs-site) | Documentation site (Docusaurus) |
| [`docs/`](docs) | Vision, architecture decisions, brand |
| [`benchmarks/`](benchmarks) | Engine, data-layer and cross-framework benchmarks |

## Build

Requirements: JDK 25, Rust (stable) for the CLI, Node 22 for the docs site.

```bash
./gradlew build                       # framework, examples, tests
./gradlew publishToMavenLocal         # then MARLIN_MAVEN_LOCAL=1 marlin new ... uses this build
./gradlew :examples:hello-modules:run --args="--profile=dev"
(cd cli && cargo build --release)     # cli/target/release/marlin
(cd docs-site && npm install && npm start)
```

Then open http://localhost:8080/api/users, http://localhost:8080/docs and
http://localhost:8080/_marlin.

## License

[Apache License 2.0](LICENSE)
