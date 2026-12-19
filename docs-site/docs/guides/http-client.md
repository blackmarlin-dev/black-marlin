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

A client with no address stops startup with the keys to set.

### Calling a service by name

For services you run, a client can name the service instead of giving its URL, or list its
instances:

```yaml
marlin:
  clients:
    payments:
      service: payments                # looked up, see below
    ledger:
      urls: [http://10.0.0.5:8080, http://10.0.0.6:8080]
```

A client has one of `url`, `urls` and `service`. A `service` name is looked up in this order:

1. `marlin.discovery.services.<name>`, a list of addresses in config:
   `services: { payments: [http://localhost:8081] }`. Handy in development and tests.
2. A discovery module on the classpath, such as [marlin-consul](#consul), which asks a registry.
3. Kubernetes, when the app runs in a cluster: the name is the Service's address,
   `http://payments`, the Service `marlin add kubernetes` writes for each app. Set
   `marlin.discovery.kubernetes.namespace` for a service in another namespace, and `.port` when
   it doesn't listen on 80. The cluster balances between pods.

If none of these applies, startup fails and names all three.

With several instances, calls go to each in turn. An instance that refuses the connection, times
out, or answers 502, 503 or 504 is skipped for `marlin.discovery.eject-for` (30s), and a retry goes
to another instance. When every instance failed recently, the client still tries the one that's
been skipped longest, so a recovered service is found again. A looked-up list is refreshed every
`marlin.discovery.refresh` (30s); when the registry can't be reached, the client keeps the last
list it had and logs one warning. When it knew no instances at all, such as while a service is
starting, it asks again after a second. Metrics count calls by client, as before; errors and the Dev UI's
call timeline show the instance each call went to.

`Http.builder().urls("ledger", List.of(...))` and `.service("payments", resolver)` do the same for
a client built by hand; a `ServiceResolver` is any function from a name to a list of URLs.

### Several services on one machine

Keep the services in one folder, each a Marlin project, and give their clients `service:` names:

```text
shop/
  orders/       # marlin.clients.payments.service: payments
  payments/
```

`marlin services` in `shop/` (or in one of the services) lists them, each one's dev port, and what
its clients call; `--graph` prints the calls as a Mermaid flowchart for a README or a pull request:

```text
2 services in /home/me/shop:

  orders    http://localhost:8080   orders/    calls payments
  payments  http://localhost:8080   payments/
```

`marlin dev` in `shop/` builds and starts them all. Each gets its own port (the one it asks for,
or the next free one), and each is told where the others are through
`marlin.discovery.services.<name>`, so `service: payments` reaches the payments that's running.
Each line of output starts with the service's name. A change rebuilds and restarts only the
service it's in. `r` restarts all of them, `o` lists their Dev UIs, and `q` stops them all.

### Consul

`marlin add consul` adds marlin-consul, which does two things when `marlin.consul.url` is set:

- **The app registers itself** under `app.name` once it listens, with a check on
  `/health/ready`, and leaves as soon as shutdown starts. During the drain delay callers stop
  picking it while it still answers requests in progress. An instance that crashed is dropped once
  its check has failed for `marlin.consul.check.deregister-after` (1 minute).
- **Clients find services there**: a client with `service: payments` calls the instances of
  `payments` whose checks pass.

```yaml
marlin:
  consul:
    url: ${CONSUL_URL:}                        # empty: off
    token: ${CONSUL_TOKEN:}                    # for a Consul with ACLs
    address: ${CONSUL_SERVICE_ADDRESS:}        # how others reach this app; empty: this machine's address
    # service: orders                          # default app.name
    # tags: [blue, eu]
    # scheme: https                            # when the app serves TLS itself
    # datacenter: dc2
    # register: false                          # only look services up
    # check: { interval: PT10S, timeout: PT5S, deregister-after: PT1M }
```

If the app can't register, it stops with the error, so an instance callers can't find never runs
unnoticed. Tests don't register unless they set `marlin.consul.register: true`. `marlin add docker`
adds a Consul agent in dev mode to `compose.yaml` (its UI is at http://localhost:8500) and points
the app at it. In Kubernetes you usually don't need Consul: service names already work there.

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
        audience: billing-api                        # for providers that want one, such as Auth0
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

With several instances, each retry goes to an instance not yet tried. Set `retries` to change how many retries a client makes; `Retry.none()` turns them off for one call.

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

## Contracts between services

A service you call can change under you: a route renamed, a field made required, an enum value
added. `marlin contract check` finds the calls that would break, before either side deploys. List
the services this app calls, and the apps that call it, in `marlin.yml`:

```yaml
services:
  payments:
    contract: ../payments                      # a Black Marlin project folder
  ledger:
    contract: https://ledger.internal/openapi.json   # or any service's OpenAPI JSON, file or URL
consumers:
  orders: ../orders                            # Black Marlin apps whose clients call this one
```

A service's calls come from the `@HttpClient` with the same name (`services.payments.client`
names another). A Black Marlin folder is compiled first if its sources changed; an OpenAPI
document can come from any framework.

```text
$ marlin contract check
orders calls payments (../payments): 3 calls checked
  error: PaymentsClient.create: payments needs title in the body, which the client's record doesn't have. Add `title` to the record, or make it optional on payments.
  error: PaymentsClient.refund: it calls POST /payments/{id}/refund, which payments doesn't serve. Closest: POST /payments/{id}/refunds. Point the client at a route payments has, or keep POST /payments/{id}/refund on payments until orders stops calling it.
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
