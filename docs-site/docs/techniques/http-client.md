---
title: HTTP client
---

# HTTP client

marlin-client calls other HTTP services. Declare an interface and Black Marlin writes the
implementation at compile time, or build calls by hand with the fluent `Http` client. Neither
needs an extra HTTP library. Calls to `http://` addresses, such as your own services, go over
HTTP/1.1 on the calling virtual thread. `https://` calls, and calls through a proxy, go through
the JDK's `java.net.http`, with HTTP/2.

## Quick start

```bash
marlin g client github            # an @HttpClient interface, its settings and a test
marlin add http-client            # or only the dependency, for Http by hand
```

```text
Created src/main/java/com/example/shelf/github/client/GithubClient.java
Created src/test/java/com/example/shelf/github/client/GithubClientTest.java
Updated src/main/resources/application.yml
Updated .env.example
Registered GithubClient in src/main/java/com/example/shelf/AppModule.java (providers)
```

`marlin g client` adds marlin-client to the build when it's missing, `marlin.clients.github` to
`application.yml` and `GITHUB_URL` to `.env.example`. Replace the example calls in the
interface with the service's own:

```java
package com.example.shelf.github.client;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Header;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.client.HttpClient;
import java.util.List;
import java.util.Optional;

@HttpClient("github")
public interface GithubClient {

    record Repo(String name, String description, String language, int forks,
                int watchers) {
    }

    record NewIssue(String title, String body) {
    }

    record Issue(long number, String title, String state) {
    }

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

Then inject it like any provider:

```java
package com.example.shelf.github.controller;

import com.example.shelf.github.client.GithubClient;
import com.example.shelf.github.client.GithubClient.Repo;
import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.core.http.HttpStatusException;

@Authenticated
@Controller("/github")
public class ReposController {

    private final GithubClient github;

    public ReposController(GithubClient github) {
        this.github = github;
    }

    @Get("/{owner}/{repo}")
    public Repo repo(@Param String owner, @Param String repo) {
        return github.find(owner, repo).orElseThrow(() -> HttpStatusException.notFound(
            "GitHub has no repository " + owner + "/" + repo + "."));
    }
}
```

Set `GITHUB_URL=https://api.github.com` in `.env`, or put that address in `application.yml`.

## Declaring a client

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

The build checks the interface and fails on these mistakes: a placeholder no `@Param`
fills, a `@Param` with no placeholder, a parameter with no annotation, two `@Body` parameters, a
`@Get` with a body, and a method that isn't a call.

The generated `GithubClient_Client` is plain code, one short method per call. It's created from
`marlin.clients.github` by the module that lists the interface in its `providers`.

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

A client with no address stops startup with the keys to set.

### Calling a service by name

For services you run, a client can name the service (`service: payments`) or list its instances
(`urls: [...]`) instead of giving one URL. In a [workspace](../fundamentals/workspaces.md),
`marlin g client payments` writes `service: payments` when `payments` is one of its apps. How names are looked up (config, Consul or
Kubernetes), how calls spread over instances, and running several services on one machine are in
[Service discovery](../microservices/service-discovery.md).

### Tokens from an identity provider

For a service that wants an OAuth2 access token, give the client `oauth2` settings instead of
`token`. It fetches tokens with the client credentials grant from Keycloak, Auth0, Entra ID,
Cognito, Okta or any OAuth2 server, and sends them as `Authorization: Bearer`:

```yaml
marlin:
  clients:
    billing:
      url: https://billing.internal
      oauth2:
        token-uri: https://id.acme.dev/oauth/token   # or issuer-uri, to discover it
        client-id: orders-api
        client-secret: ${BILLING_CLIENT_SECRET}
        scope: invoices:write
        audience: billing-api            # for providers that want one, such as Auth0
```

A token is reused until a minute before it expires (halfway, for tokens that last under two
minutes), and one call fetches it while the others wait. When the service answers 401 anyway,
the client fetches a new token and tries once more.

The client proves who it is with `client_secret_basic` (the default), `client_secret_post`, or
`private_key_jwt` for providers that disallow shared secrets: set `private-key` to a PKCS#8 PEM,
RSA or EC P-256, and the client signs a short-lived assertion with it. Set `auth-method` to
choose. A `client-secret` rotated through a config reload is used from the next fetch.

`oauth2` can't be combined with `token` or `username`; startup says to keep one. For other
calls, such as a gRPC channel, build `OAuth2Tokens` yourself and call `tokens.token()`.

## Calls by hand

`Http` is the same client without an interface: build one per service and share it.

```java
Http github = Http.builder()
    .baseUrl("https://api.github.com")
    .bearer(token)
    .build();

Repo repo = github.get("/repos/{owner}/{repo}", "octocat", "hello-world")
    .json(Repo.class);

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

Every call sends `Accept-Encoding: gzip`, and a gzipped answer arrives unpacked, without its
`Content-Encoding` and `Content-Length` headers. The 10 MB limit counts the unpacked body, so a
small compressed answer can't fill memory. A call that sets its own `Accept-Encoding` header gets
the body exactly as it was sent.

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

Left uncaught, a failed call answers **502 Bad Gateway**, or **504 Gateway Timeout** for a
timeout. The caller sees only which service failed. What the service said goes to the log. The
dev and test profiles show the full message, which says what to change:

```text
GET https://api.github.com/repos/openjdk/jdk didn't answer within 10s. Raise
  marlin.clients.github.timeout, or call .timeout(...) on this call, if the service is
  slow.
```

## Retries

Calls that are safe to repeat are retried. These are:

- GET, HEAD, OPTIONS, PUT and DELETE;
- any call with an `Idempotency-Key` header.

They're retried on 429, 502, 503 and 504, and when the connection fails. A call that couldn't
connect is retried whatever its method, because the service never saw it.

The wait between attempts doubles each time, with jitter, up to 5 seconds. A `Retry-After` header
is honoured when it asks for no more than that; a longer one ends the retries, and `retryAfter()`
on the exception says how long the service asked for.

With several instances, each retry goes to an instance not yet tried. Set `retries` to change
how many retries a client makes; `Retry.none()` turns them off for one call.

## Inside a request

- **Request id.** Each call sends the request's `X-Request-Id` along, so logs on both sides can
  be matched.
- **Dev UI.** In dev mode, the [Dev UI](../fundamentals/dev-mode.md) shows each call in the
  request's timeline, next to its SQL: the method, the URL without its query string, the time
  taken and the status.
- **Parallel calls.** Calls block, which costs nothing on the virtual thread each request runs
  on. To make calls at the same time, use `Promise`:

```java
Promise<Repo> repo = Async.async(() -> github.repo(owner, name));
Promise<List<Repo>> others = Async.async(() -> github.repos(owner, 100));
return new Overview(Async.await(repo), Async.await(others));
```

## Interceptors

An interceptor sees each attempt of each call. Use one to sign requests, add headers or log;
it can also answer without calling the service.

```java
Http payments = Http.builder()
    .baseUrl("https://payments.example.com")
    .intercept((request, chain) -> {
        request.header("X-Signature",
            hmac(request.method(), request.uri(), request.body()));
        return chain.proceed(request);
    })
    .build();
```

To use an interceptor with a declared client, take the interface out of `providers` and build
it in a `@Provides` method:

```java
@Provides
static GithubClient github(Config config) {
    return new GithubClient_Client(Http.builder().fromConfig(config, "github")
        .intercept((request, chain) -> chain.proceed(request.header("X-Shelf", "1")))
        .build());
}
```

## Contracts between services

A service you call can change under you: a route renamed, a field made required, an enum value
added. `marlin contract check` finds the calls that would break, before either side deploys. List
the services this app calls, and the apps that call it, in `marlin.yml`:

```yaml
services:
  payments:
    contract: ../payments                      # a Black Marlin project folder
  ledger:
    contract: https://ledger.internal/openapi.json   # any OpenAPI JSON, file or URL
consumers:
  orders: ../orders               # Black Marlin apps whose clients call this one
```

A service's calls come from the `@HttpClient` with the same name (`services.payments.client`
names another). A Black Marlin folder is compiled first if its sources changed; an OpenAPI
document can come from any framework.

```text
$ marlin contract check
orders calls payments (../payments): 3 calls checked
  error: PaymentsClient.create: payments needs title in the body, which the client's
    record doesn't have. Add `title` to the record, or make it optional on payments.
  error: PaymentsClient.refund: it calls POST /payments/{id}/refund, which payments
    doesn't serve. Closest: POST /payments/{id}/refunds. Point the client at a route
    payments has, or keep POST /payments/{id}/refund on payments until orders stops
    calling it.
2 errors, 0 warnings
```

Errors are calls that would fail:

- a method and path the service doesn't serve (placeholders match by position, so `{paymentId}`
  and `{id}` are the same);
- a required query or header parameter the client doesn't send;
- a required body field the client's record doesn't have, a body the service needs but doesn't
  get, or JSON sent to a route that reads a form;
- a field whose type the other side can't read, such as a decimal sent where a whole number is
  expected;
- an enum constant the client can send that the service doesn't accept, or one the service can
  answer that the client's enum doesn't have.

Warnings are fields the client reads but the service never sends (they're always null), and text
where the other side expects one of a set of values. Errors make the command exit 1, so it can
run in CI. Run it in both repositories: in the caller with `services`, it checks before the
caller deploys; in the service with `consumers`, it stops the service from deploying a change
its callers can't handle. `marlin contract check payments` checks one entry.

## Testing

`StubServer`, from marlin-testing, stands in for the other service. Point the client at it with
a property and call your own route:

```java
package com.example.shelf.github;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.StubServer;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReposControllerTest {

    @Test
    void readsTheRepositoryFromGithub() {
        try (StubServer github = StubServer.start();
             TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.clients.github.url", github.url())
                 .start()) {
            github.on("GET", "/repos/{owner}/{repo}")
                .reply(200, Map.of("name", "jdk", "language", "Java", "forks", 5800));
            var ada = app.client().as(TestUser.of("ada"));

            var repo = ada.get("/github/openjdk/jdk");
            assertEquals(200, repo.status());
            assertEquals("/repos/openjdk/jdk", github.lastRequest().path());
        }
    }

    @Test
    void aMissingRepositoryIsA404AndAnOutageA502() {
        try (StubServer github = StubServer.start();
             TestApp app = TestApp.builder(AppModule.class)
                 .property("marlin.clients.github.url", github.url())
                 .start()) {
            github.on("GET", "/repos/{owner}/{repo}").reply(404).reply(503);
            var ada = app.client().as(TestUser.of("ada"));

            assertEquals(404, ada.get("/github/openjdk/nope").status());
            assertEquals(502, ada.get("/github/openjdk/jdk").status());
        }
    }
}
```

Each stub can:

- answer with its replies in order, repeating the last:
  `.reply(503).reply(200, body)` tests a retry;
- add a header to the last reply, such as `.header("Retry-After", "1")`;
- wait before answering, with `.delay(...)`, to test a timeout.

A request no stub matches gets a 404 that names the stub to add.

For a test of the client alone, without an app, create the generated class directly, as the
test `marlin g client` writes does:

```java
private final StubServer service = StubServer.start();
private final GithubClient github =
    new GithubClient_Client(Http.builder().baseUrl(service.url()).build());
```

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `@HttpExchange` interfaces, or OpenFeign's `@FeignClient` | `HttpService` from `@nestjs/axios` | `@HttpClient` interface, implemented at compile time |
| `RestClient` | `fetch` or axios | `Http.builder()` |
| `spring.http.client` settings, or Feign's per-client config | `HttpModule.register({ baseURL, timeout })` | `marlin.clients.<name>` |
| Spring Retry or Resilience4j | axios-retry | Retries built in for calls safe to repeat |
| WireMock or `MockRestServiceServer` | nock | `StubServer` |
| Spring Cloud Contract | Pact | `marlin contract check` |

## When it fails

**A placeholder and a parameter that don't match**:

```text
GithubClient.java:26: error: @Param name on GithubClient.repo has no {name} in the path
  "/repos/{owner}/{repo}". Add {name} to the path, or name one of {owner}, {repo}.
```

**A parameter with no annotation**:

```text
GithubClient.java:32: error: Parameter perPage of GithubClient.repos has no @Param,
  @Query, @Header or @Body, so Black Marlin doesn't know where to send it. Add one:
  @Query("perPage") sends it as ?perPage=..., @Header as a header, @Body as the JSON
  body.
```

**A body on a GET**:

```text
GithubClient.java:32: error: GithubClient.repos is a @Get with a @Body. GET requests
  don't carry a body: send it as @Query parameters, or use @Post.
```

**A client without an address** stops the app as it starts:

```text
ConfigException: The github client has no address. Set marlin.clients.github.url in
  application.yml, such as `url: ${MARLIN_CLIENTS_GITHUB_URL:https://api.example.com}`,
  or marlin.clients.github.service to call a service by name.
```

**Two kinds of credentials**:

```text
ConfigException: The github client has both marlin.clients.github.oauth2 and a fixed
  token or username. Keep one: oauth2 fetches tokens itself.
```

**The service failed**, in the dev and test profiles' 502:

```text
GET https://api.github.com/repos/openjdk/jdk answered 503. The service failed; Black
  Marlin retries calls that are safe to repeat (marlin.clients.github.retries).
```

## Related pages

- [Service discovery](../microservices/service-discovery.md): calling services by name
- [gRPC](../microservices/grpc.md): the other way to call services you run
- [Errors](../overview/errors.md): what callers see when a call fails
- [Files](files.md): signing AWS calls with `SigV4`
