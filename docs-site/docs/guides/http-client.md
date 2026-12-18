---
title: Calling other services
---

# Calling other services

marlin-client calls other HTTP services. Declare an interface and Black Marlin writes the
implementation at compile time, or build calls by hand with the fluent `Http` client. Both sit
on `java.net.http`, so there's no extra HTTP library.

```bash
marlin g client github            # an @HttpClient interface, its settings and a test
marlin add http-client            # only the dependency, for Http by hand
```

`marlin g client` adds marlin-client to the build when it's missing. It also writes:

- `GithubClient`, the interface;
- `marlin.clients.github` in `application.yml`, and `GITHUB_URL` in `.env.example`;
- `GithubClientTest`, a test against a stub server.

It registers the interface in the module's `providers`.

## Declaring a client

```java
@HttpClient("github")
public interface GitHub {

    @Get("/repos/{owner}/{repo}")
    Repo repo(@Param String owner, @Param String repo);

    @Get("/repos/{owner}/{repo}")
    Optional<Repo> find(@Param String owner, @Param String repo);

    @Get("/users/{user}/repos")
    List<Repo> repos(@Param String user, @Query("per_page") int perPage);

    @Post("/repos/{owner}/{repo}/issues")
    Issue open(@Param String owner, @Param String repo, @Body NewIssue issue,
               @Header("Idempotency-Key") String key);
}
```

The annotations are the ones controllers use:

| On | Use |
| --- | --- |
| a method | `@Get`, `@Post`, `@Put`, `@Patch` or `@Delete` with the path, which may hold `{placeholders}` |
| a parameter | `@Param` fills a placeholder, `@Query` adds a query parameter, `@Header` a header, `@Body` the JSON body |

Path values are percent-encoded, so a value can't change the URL's shape: `a/b` becomes `a%2Fb`.
A null `@Query` or `@Header` is left out. A collection adds the parameter once per item.

A method returns one of these:

| Return type | You get |
| --- | --- |
| a record, `List<Repo>`, `Map<...>`, any type Jackson reads | the JSON body, decoded |
| `Optional<T>` | the body, or empty when the service answers 404 |
| `void` | nothing; the call just has to succeed |
| `String`, `byte[]` | the body as text or bytes |
| `InputStream` | the body as a stream, for large downloads; close it when done |
| `Response` | status, headers and body |
| `Promise<T>` | the call, running on its own virtual thread |

Default methods are left alone, so they can combine calls.

The build checks the interface and fails on these mistakes:

- a placeholder no `@Param` fills;
- a `@Param` with no placeholder;
- a parameter with no annotation;
- two `@Body` parameters;
- a `@Get` with a body;
- a method that isn't a call.

The generated `GitHub_Client` is plain code, one short method per call. List the interface in a
module's `providers` and inject it like any provider:

```java
@Module(providers = {GitHub.class, StarsService.class}, controllers = StarsController.class)
public final class StarsModule {}
```

## Settings

Each client reads `marlin.clients.<name>`:

```yaml
marlin:
  clients:
    github:
      url: ${GITHUB_URL:https://api.github.com}
      timeout: 10s              # per attempt; default 10s
      connect-timeout: 5s       # default 5s
      retries: 2                # default 2
      token: ${GITHUB_TOKEN:}   # sent as Authorization: Bearer
      headers:
        Accept: application/vnd.github+json
```

`username` and `password` send Basic credentials instead of a token. `forward-authorization: true`
sends the caller's own `Authorization` header along. Turn it on only for services you run that
accept the same tokens.

A missing `url` stops startup with the key to set.

## Calls by hand

`Http` is the same client without an interface: build one per service and share it.

```java
Http github = Http.builder()
    .baseUrl("https://api.github.com")
    .bearer(token)
    .build();

Repo repo = github.get("/repos/{owner}/{repo}", "octocat", "hello-world").json(Repo.class);

List<Repo> repos = github.get("/users/{user}/repos", user)
    .query("per_page", 100)
    .json(new TypeReference<List<Repo>>() {});

github.post("/repos/{owner}/{repo}/issues", owner, repo)
    .idempotencyKey(requestId)
    .body(newIssue)
    .send();
```

Each `get`, `post`, `put`, `patch` and `delete` call can add:

- `.query(...)` and `.header(...)`;
- a body: `.body(record)` for JSON, `.form(map)`, or `.body(text, contentType)`;
- `.timeout(...)` and `.retry(...)` for that one call.

Then it ends with what you want back: `.json(type)`, `.optional(type)`, `.text()`, `.bytes()`,
`.stream()` or `.send()`. `Http.fromConfig(config, "github")` builds one from the settings above.

Answers are read into memory up to 10 MB; `maxBody(...)` raises the limit, and `.stream()` has none.

## When a call fails

Failures are thrown as an `HttpCallException`. Each subtype is one kind of failure:

| Exception | When |
| --- | --- |
| `HttpCallException.Status` | the service answered outside 2xx: `status()`, `body()`, `problem()`, `retryAfter()` |
| `HttpCallException.Timeout` | no answer within the timeout |
| `HttpCallException.Unreachable` | no answer at all: connection refused, unknown host, TLS failure |
| `HttpCallException.BadBody` | the answer didn't decode into the type asked for |

```java
try {
    return github.repo(owner, name);
} catch (HttpCallException.Status e) {
    if (e.isNotFound()) {
        throw HttpStatusException.notFound("No repository " + owner + "/" + name + ".");
    }
    throw e;
}
```

The messages say what to change, for example
`GET https://api.github.com/repos/x/y didn't answer within 10s. Raise marlin.clients.github.timeout ...`.

Left uncaught, a failed call answers **502 Bad Gateway**, or **504 Gateway Timeout** for a
timeout. The caller sees only which service failed. What the service said goes to the log. The
dev and test profiles show the full message.

## Retries

Calls that are safe to repeat are retried. These are:

- GET, HEAD, OPTIONS, PUT and DELETE;
- any call with an `Idempotency-Key` header.

They're retried on 429, 502, 503 and 504, and when the connection fails. A call that couldn't
connect is retried whatever its method, because the service never saw it.

The wait between attempts doubles each time, with jitter, up to 5 seconds. A `Retry-After` header
is honoured when it asks for no more than that; a longer one ends the retries, and `retryAfter()`
on the exception says how long the service asked for.

Set `retries` to change how many retries a client makes; `Retry.none()` turns them off for one call.

## Inside a request

- **Request id.** Each call sends the request's `X-Request-Id` along, so logs on both sides can
  be matched.
- **Dev UI.** In dev mode, the [Dev UI](dev-mode.md) shows each call in the request's timeline,
  next to its SQL. It shows the method, the URL without its query string, the time taken and
  the status.
- **Parallel calls.** Calls block, which costs nothing on the virtual thread each request runs
  on. To make calls at the same time, use `Promise`:

```java
Promise<Repo> repo = Async.async(() -> github.repo(owner, name));
Promise<List<Issue>> issues = Async.async(() -> github.issues(owner, name));
return new Overview(Async.await(repo), Async.await(issues));
```

## Interceptors

An interceptor sees each attempt of each call. Use one to sign requests, add headers or log;
it can also answer without calling the service.

```java
Http payments = Http.builder()
    .baseUrl("https://payments.example.com")
    .intercept((request, chain) -> {
        request.header("X-Signature", hmac(request.method(), request.uri(), request.body()));
        return chain.proceed(request);
    })
    .build();
```

To use an interceptor with a declared client, provide it yourself:

```java
@Provides
static GitHub github(Config config) {
    return new GitHub_Client(Http.builder().fromConfig(config, "github").intercept(...).build());
}
```

## Testing

`StubServer`, from marlin-testing, stands in for the other service:

```java
try (StubServer github = StubServer.start();
     TestApp app = TestApp.builder(AppModule.class)
         .property("marlin.clients.github.url", github.url())
         .start()) {

    github.on("GET", "/repos/{owner}/{repo}").reply(200, Map.of("name", "hello-world", "stars", 42));

    assertEquals(200, app.client().get("/stars/octocat/hello-world").status());

    assertEquals("/repos/octocat/hello-world", github.lastRequest().path());
}
```

Each stub can:

- answer with its replies in order, repeating the last:
  `.reply(503).reply(200, body)` tests a retry;
- add a header to the last reply, such as `.header("Retry-After", "1")`;
- wait before answering, with `.delay(...)`, to test a timeout.

A request no stub matches gets a 404 that names the stub to add.

For a unit test without an app, create the generated class directly:
`new GitHub_Client(Http.builder().baseUrl(github.url()).build())`.
