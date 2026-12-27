---
title: "OpenAPI and Swagger UI"
sidebar_label: OpenAPI
---

# OpenAPI and Swagger UI

Black Marlin writes an OpenAPI 3.1 document of your API from the compiled code and serves it,
with Swagger UI to try the routes. You don't annotate anything for it: paths, parameters,
bodies, constraints, statuses, access rules and your exceptions are already in the code.

It works the other way too. A frontend team can write the API it wants as a contract, and the
CLI scaffolds a backend from it, checks the backend against it as it's built, and shares
contracts and clients through a Git repository.

Use the served document to read and try the API, and to give other tools a spec. Use the
contract commands when the frontend designs the API before the backend exists, or when two
teams need a check that they still agree.

## Quick start

New apps have `marlin-openapi`, and the `dev` profile turns it on. Start the app and open
`http://localhost:6275/docs` for Swagger UI, or `/openapi.json` for the document:

```bash
marlin dev
```

![Swagger UI at /docs, listing the orders routes with a lock on each protected one](/img/docs/swagger-ui.webp)

An app created before it can add it with `marlin add openapi`. Take this route:

```java
@Controller("/orders")
@Roles("ORDER_MANAGER")
public final class OrdersController {

    @Post
    @Status(201)
    @Idempotent
    @RateLimit(requests = 10, per = "PT1M")
    public Order create(@Body CreateOrder body) { ... }

    @Get("/{id}")
    public Order find(@Param UUID id) throws OrderNotFound { ... }
}

public record CreateOrder(
    @NotBlank @Size(max = 80) String name,
    @Min(1) @Max(99) int quantity) {
}

@ErrorStatus(value = 404, title = "Order not found")
public final class OrderNotFound extends RuntimeException { ... }
```

Its document, shortened to each response's description (every error response's body is the
shared `Problem` schema):

```json
"/orders": {
  "post": {
    "operationId": "OrdersController_create",
    "tags": ["Orders"],
    "parameters": [{ "name": "Idempotency-Key", "in": "header", ... }],
    "requestBody": { "$ref": "#/components/schemas/CreateOrder" },
    "security": [{ "bearerAuth": [] }],
    "description": "Requires: role ORDER_MANAGER.",
    "responses": {
      "201": "Success: Order",
      "409": "A request with this Idempotency-Key is still running; ...",
      "422": "This Idempotency-Key was already used for a different request",
      "429": "Too many requests: 10 per PT1M per caller; ...",
      "401": "Not signed in, or the credential is invalid",
      "403": "Signed in, but without role ORDER_MANAGER",
      "default": "Error (RFC 9457 problem)"
    }
  }
},
"/orders/{id}": {
  "get": {
    "responses": { "200": ..., "404": "Order not found (OrderNotFound)", ... }
  }
}
```

```json
"CreateOrder": {
  "type": "object",
  "properties": {
    "name": { "type": "string", "minLength": 1, "maxLength": 80 },
    "quantity": {
      "type": "integer", "format": "int32", "minimum": 1, "maximum": 99
    }
  },
  "required": ["name", "quantity"]
}
```

## What goes into the document

The processor records each route in `marlin-metadata.json` at compile time, and the document is
built from that file on the first request. Nothing is scanned at runtime.

| In the code | In the document |
| --- | --- |
| A controller method | An operation: `operationId` `OrdersController_create`, tagged with the controller's name |
| `@Param`, `@Query`, `@Header` | Parameters, with their constraints as schema keywords |
| A `@Body` record | The request body, and a schema in `components` |
| `@NotBlank`, `@Size`, `@Min`, `@Pattern`... | `minLength`, `maxLength`, `minimum`, `pattern`... |
| A record, an enum, a sealed interface | An object schema, a string `enum`, a `oneOf` |
| The return type, `@Status` | The success response; each listed status of a `Response<T>` |
| `void`, `Download`, an event stream | No content; a binary file with 206 and 304; `text/event-stream` |
| `@Roles`, `@Permission`, `@Authenticated` | `security`, 401, 403 naming what's missing, and `Requires: ...` |
| `@Idempotent` | The `Idempotency-Key` header, 409 and 422 |
| `@RateLimit` | 429 with its `RateLimit-*` and `Retry-After` headers |
| An `@ErrorStatus` exception in `throws` | Its status, with its title |
| Everything | A `default` [problem](../overview/errors.md) response, and the `Problem` schema |

- Security schemes come from the app's authenticators: `JwtAuthenticator` gives `bearerAuth`.
- The title and version are `app.name` and `app.version`.
- Marlin's own facts go in `x-marlin-` keys for tools that read them: `x-marlin-access`,
  `x-marlin-errors`, `x-marlin-rate-limit`, `x-marlin-guards`, and the cache tags
  `x-marlin-reads` and `x-marlin-changes`.
- An app with [Kafka events](../microservices/kafka.md) also serves `/asyncapi.json`: an AsyncAPI
  document of its topics.

Two things aren't there yet. Operations have no summaries or descriptions beyond `Requires:`,
since no annotation or Javadoc feeds them. And the 400 that an invalid body gets is covered by
`default`, not listed on its own.

## Configuration

```yaml
marlin:
  openapi:
    enabled: true          # /openapi.json, and /asyncapi.json with Kafka events
    ui: true               # Swagger UI at /docs
```

| Key | Default | What it does |
| --- | --- | --- |
| `marlin.openapi.enabled` | `true` in `dev`, else `false` | Serves the document |
| `marlin.openapi.ui` | `true` in `dev`, else `false` | Serves Swagger UI |
| `marlin.openapi.path` | `/openapi.json` | Where the document is |
| `marlin.openapi.ui-path` | `/docs` | Where Swagger UI is |
| `marlin.asyncapi.path` | `/asyncapi.json` | Where the AsyncAPI document is |

Swagger UI is bundled in the jar, so `/docs` works offline and loads nothing from a CDN. The
document lists every route and who may call it: turn it on outside `dev` only where that's fine
to show, such as staging.

## Contract first

When the frontend designs the API before the backend exists, it writes the API it wants as an
OpenAPI contract. The CLI lints it, scaffolds the backend from it, and checks the backend
against it as it's built (ADR 0045).

### Write and lint the contract

`marlin contract prompt` prints the rules and a starter contract, to follow by hand or give an
AI tool. Save the contract as YAML or JSON, then lint it:

```bash
marlin contract prompt
marlin contract lint api-contract.yaml
```

The linter checks that every route declares its security, path parameters are required,
operation IDs are unique, an ID has one type everywhere, collection GET routes are paged, and
creates and replacements send every required field the server doesn't supply. It checks the
contract's shape, not whether the product's behaviour is right.

Declare access in OpenAPI `security`, with `security: []` for a public route. Roles and
permissions go in `x-marlin-roles` and `x-marlin-permissions` on the operation:

```yaml
paths:
  /orders:
    post:
      operationId: createOrder
      security:
        - bearerAuth: []
      x-marlin-roles: [ORDER_MANAGER]
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: '#/components/schemas/CreateOrder'
      responses:
        '201':
          description: Created order
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/Order'
```

On schema properties, `x-marlin-unique`, `x-marlin-index`, `x-marlin-references`,
`x-marlin-tenant` and `x-marlin-computed` give the data layer its rules.

### Scaffold the backend

Preview, then write:

```bash
marlin scaffold --from api-contract.yaml --dry-run
marlin scaffold --from api-contract.yaml
```

```text
Would create src/main/java/com/example/books/books/BooksModule.java
Would create src/main/java/com/example/books/books/controller/BooksController.java
Would create src/main/java/com/example/books/books/dto/Book.java
Would create src/main/java/com/example/books/books/entity/BookEntity.java
Would create src/main/java/com/example/books/books/repository/BooksRepository.java
Would create src/main/java/com/example/books/books/service/BooksService.java
Would create src/main/java/com/example/books/database/DatabaseModule.java
Would create src/main/resources/db/migration/V1__contract_resources.sql
Would update build.gradle.kts (Postgres capability)
Would update src/main/resources/application.yml (Postgres capability)
Would update .env.example (Postgres capability)
Scaffolded 3 routes and 1 data resource from api-contract.yaml.
```

It writes and registers controllers, request and response records, parameters, access
annotations and service methods. Email formats, lengths, bounds and patterns become
validation annotations. A field the server supplies, such as a `readOnly` id, isn't required in
requests. CRUD-shaped resources also get tables, repositories and a migration, and the Postgres
capability when the app hasn't got it. Review the migration, then run `marlin db sync` so the
build checks the entities against the schema.

How fields map to columns:

- An array of strings, UUIDs or integers becomes a Postgres array column (`text[]`, `uuid[]`,
  `integer[]` or `bigint[]`).
- An array of objects becomes a child table.
- An inline enum gets a named enum type, also inside an array. A field `genres` on `Book`
  becomes `BookGenre`.
- Any other list or map is stored as `jsonb`, in a record nested in the entity
  (`@Json GenresJson genres`). The service wraps and unwraps it, so the API still sends a plain
  list or map.
- `page` and `size` query parameters page the list, which answers either a plain array or an
  `{items, page, size, total}` object.
- `x-marlin-references` becomes a foreign key when the target is a CRUD resource in the same
  contract. Otherwise the scaffold says no foreign key was written.

Existing files are kept. On a later run, files that differ from what would be generated are
listed for you to review; your edits are never replaced.

Operations that aren't CRUD become service stubs marked as contract stubs. In the `dev`
profile, a stub whose success response has a JSON example answers with it while the logic is
written; otherwise it answers 501 naming the service method to write. Only the first success
response of each operation is scaffolded. Declared error responses aren't, so add those
exceptions yourself.

### Check the backend against the contract

From the backend project:

```bash
marlin contract check --requested api-contract.yaml
```

```text
Requested contract: 1 of 2 routes served, 0 answering 501
  error: requested.POST /orders/{id}/cancel: the contract requests
    POST /orders/{id}/cancel, which orders doesn't serve yet. Closest: POST /orders. Add
    the route to orders, or record the difference in contract-exceptions.yaml with a
    reason.
1 error, 0 warnings
```

It counts the routes served and the ones still answering 501, and reports route, parameter,
body and response mismatches. It exits 1 when a required part doesn't match, so it can gate CI.

It also warns when the contract lists a 4xx answer that a served route won't give. A route
gives the statuses of the exceptions in its `throws`
([Your own exceptions](../overview/errors.md#your-own-exceptions)), and the ones Marlin answers
itself: 400, 405, 406, 409, 413 and 415; 401 and 403 when it isn't public; 422 when it's
idempotent; 429 when it's rate limited. A warning doesn't fail the check, since an exception
thrown deeper in a service can still answer that status.

A difference both teams agreed on goes in `contract-exceptions.yaml`, beside the contract:

```yaml
exceptions:
  - method: POST
    path: /orders/{id}/cancel
    reason: Cancelling waits for the billing API to support refunds.
```

```text
Requested contract: 1 of 2 routes served, 0 answering 501
  exception: POST /orders/{id}/cancel — Cancelling waits for the billing API to support
    refunds.
0 errors, 0 warnings
```

An exception that no longer matches a problem fails the check, so it's removed once the route
is built.

### Share contracts in a Git repository

A shared repository holds each API's requested contract, the published API and the generated
client. Create one in its own folder:

```bash
cd ../api-contracts
marlin contracts init
```

This writes `marlin-contracts.yml` and runs `git init` if needed. The frontend keeps its
requested contract at `<api>/requested/api-contract.yaml`. The backend publishes from its
project:

```bash
marlin contracts publish --repository ../api-contracts --version 1.4.0
```

```text
api-contracts/
├── marlin-contracts.yml
└── orders/
    ├── CHANGES.md
    ├── clients/ts/api.ts
    └── published/
        ├── client.json
        └── openapi.json
```

The version defaults to `app.version`, then the Gradle project version. A breaking change stops
the publish until it's explained, with `--breaking` and an explicit `--version`:

```bash
marlin contracts publish --repository ../api-contracts \
  --version 2.0.0 --breaking "Removed the legacy search route"
```

Set `contracts.repository` in `marlin.yml` to leave out `--repository`. Committing, pushing and
who may write to the repository stay with your team and Git.

`contract lint`, `contract check --requested` and `ts-client --from` take a local repository or
a Git URL followed by `#<api>`, the key under `apis` in `marlin-contracts.yml`. Add `@<branch>`
or `@<tag>` to pin a revision:

```bash
marlin contract lint ../api-contracts#orders
marlin contract check --requested ../api-contracts#orders
marlin ts-client --from ../api-contracts#orders --out ../web/src/api.ts
```

`lint` and `check --requested` read the requested contract; `ts-client --from` reads the
published client.

## Testing

The document comes from the same metadata as the routes, so it can't drift from the code.
What's worth testing is the agreement with other teams:

```bash
marlin contract lint api-contract.yaml                       # in the frontend's CI
marlin contract check --requested ../api-contracts#orders    # in the backend's CI
```

To check something in the served document itself, turn it on in a test:

```java
class OpenApiTest {

    @Test
    void theDocumentListsTheOrderRoutes() {
        try (TestApp app = TestApp.builder(AppModule.class)
                .property("marlin.openapi.enabled", "true")
                .start()) {
            var spec = app.client().get("/openapi.json");

            assertEquals(200, spec.status());
            assertTrue(spec.body().contains("\"/orders/{id}\""));
            assertTrue(spec.body().contains("Order not found (OrderNotFound)"));
        }
    }
}
```

## Coming from Spring Boot or NestJS

| Spring Boot (springdoc-openapi) | NestJS (`@nestjs/swagger`) | Black Marlin |
| --- | --- | --- |
| Add `springdoc-openapi-starter-webmvc-ui` | `SwaggerModule.setup("api", app, document)` | In new apps already; `marlin add openapi` |
| `/v3/api-docs`, `/swagger-ui.html` | `/api-json`, `/api` | `/openapi.json`, `/docs` |
| `@Schema` on fields | `@ApiProperty`, or the CLI plugin | Nothing: from the records and their constraints |
| `@ApiResponse` per status | `@ApiResponse` per status | From `@Status`, `throws`, access, `@Idempotent`, `@RateLimit` |
| `@Operation(summary = ...)` | `@ApiOperation({ summary })` | Not yet |
| openapi-generator's `spring` generator | No built-in generator | `marlin scaffold --from` |
| Contract tests (Spring Cloud Contract, Pact) | Pact | `marlin contract check --requested` |

The document is built from compiled metadata, not by reflection over controllers, and only
when it's first asked for.

## When it fails

**`/docs` answers 404.** It's off outside the `dev` profile. Set `marlin.openapi.ui: true` in
that profile's config.

**The linter finds problems** and exits 1, one line each with the fix:

```text
error: GET /orders has no security requirement. Add `security` or `security: []` to mark
  it intentionally public.
error: GET /orders returns a list without paging. Add `page` and `size` query parameters
  (the response an array, or an object with `items`, `page`, `size` and `total`), or
  `limit` and `cursor` with an `items`/`next` response.
error: id has type uuid at components.schemas.Order.id, but integer at GET /orders/{id}.
  Use one ID type throughout the contract.
3 errors, 0 warnings
```

**An exception is no longer needed.** The route was built or the contract changed:

```text
error: requested.POST /orders/{id}/refund: the exception is no longer needed or doesn't
  match a requested operation. Remove it, or update its method and path. Reason: Refunds
  wait for the billing API.
```

## Related pages

- [TypeScript client](typescript-client.md): a typed client from the same metadata
- [Errors](../overview/errors.md): the problem responses and your own exceptions
- [Access rules](../security/access-rules.md): what `security`, 401 and 403 come from
- [Dev mode](../fundamentals/dev-mode.md): `d` opens `/docs`
- [CLI](../cli/overview.md): every `contract`, `contracts` and `scaffold` option
