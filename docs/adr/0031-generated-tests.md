# 0031. Tests generated from the app's metadata

**Status:** accepted, built · **Date:** 2026-12-19

## Context
`marlin g co` and `marlin g res` write a test next to each new class, but it only covers what the
template knows: `GET /orders` answers 200, or the resource's create, read, update and delete.
After a controller grows a route, a constraint or a role, its tests are written by hand, and the
first tests anyone writes are the same every time: the route works for an allowed caller, it
refuses strangers, and it rejects each invalid field.

The build already knows all of that. `marlin-metadata.json` records every route's method, path,
status, access rule (roles, permissions, groups, rules, second factor), idempotency, rate limit,
parameters with their constraints, and the body record with its fields and constraints.
`AccessContract` checks 401 and 403 for every route in one dynamic test, but it says nothing
about a route's success or its validation, and a failure there doesn't read like a test someone
wrote.

What others do:
- Spring and NestJS generate an empty test class with the context loaded.
- Schemathesis and Dredd fuzz a running API from its OpenAPI spec. They find crashes, but the
  tests aren't code in the project that a developer reads and keeps.
- IDE "generate test" actions write one empty method per public method.

## Decision

### T1. The command
```bash
marlin g test c OrdersController     # each route of the controller
marlin g test s OrdersService        # each public method of the service
marlin g test res OrdersModule       # the module's controllers and services
marlin g test OrdersController       # the kind found from the name
```
- `c`, `s` and `res` match `marlin g`'s kinds (`controller`, `service` and `resource` also work).
  Without a kind, the name is looked up among controllers, services and modules.
- The source is the metadata, not the Java files: the CLI compiles the app first when the
  metadata is missing or older than the sources.
- The test goes where `marlin g` puts tests: the class's package under `src/test/java`.
- When the test class exists, only test methods it doesn't have yet are added, with their
  imports; existing methods are never changed. Running the command again after adding a route
  adds that route's tests.
- `--dry-run` prints the files and methods.

### T2. Controller tests
Each class is `@MarlinTest(<the app's root module>.class)`, like the tests `marlin g` writes, so
Main-level providers such as the authenticator are there. For each route:
- **Success:** the request an allowed caller makes, with a valid body, answers the route's
  status. The caller is `client.as(TestUser.of("test-user").roles(...).permissions(...))` with
  the roles and permissions the rule needs (the first for `ANY`, all for `ALL`), a group's first
  member, and `.secondFactor()` when the route needs one. A record response is read with
  `response.json(Type.class)`.
- **Validation:** one test per constraint on the body and the parameters, each sending the valid
  request with one field broken (missing, too short, too long, not an email, below the minimum,
  above the maximum), asserting 400 and the field's name in the problem's `errors`. A `@Pattern`
  gets no generated test, since the build can't produce a value that breaks an arbitrary pattern.
- **Access:** 401 without credentials for a protected route, and 403 for a signed-in caller
  without the roles or permissions.

Valid values come from the field's type and constraints: text of a length the constraints allow,
an email address, a number within the bounds, an enum's first constant, a nested record or a list
of one. Text and emails carry `System.nanoTime()` when the length allows it, so tests that create
rows don't collide on unique columns. A route with `@Idempotent(required = true)` sends an
`Idempotency-Key`; a form body uses `postForm`, with a small text file for each `Upload`.

The body is a `Map` built by one helper method per body record (`validCreateOrder()`), so each
validation test reads as "the valid request, with this one change".

**Path parameters.** A route such as `GET /orders/{id}` needs a row that exists. When the same
controller has a `POST` on the parent path (`/orders`) whose response has a field named like the
parameter, the test creates one first and uses its value. Otherwise the success test is written
with `@Disabled`, a reason that names what it needs, and a line in the command's output.
`@Permission(rule = ...)` routes are handled the same way: the rule decides with data the
generator can't see.

### T3. Service tests
`@MarlinTest(<the app's root module>.class)`, with the service as a test parameter, and one
test per public method: it builds example arguments (records filled with valid values as in T2),
calls the method, and asserts the result isn't null. These are scaffolds: the generator doesn't
know what the method should return, and the output says so. A method taking an id (a `UUID`,
number or text parameter named `id` or ending in `Id`) gets one from another method of the service
whose name starts like a create (`create`, `add`, `register`, `save`, `insert`, `new`) and which
returns a record with that component; without one, it's written with `@Disabled` and the reason.
`res` leaves out providers named `...Repository`.

The processor adds the service's public methods to the metadata (T4), so nothing parses Java.

### T4. Metadata
Two additions to `marlin-metadata.json`, read by `cli/src/metadata.rs`:
- `"enums": {"com.acme.OrderStatus": ["PENDING", "PAID"]}` for every enum a schema field uses.
  The OpenAPI builder uses it too: an enum field becomes `{"type": "string", "enum": [...]}`
  instead of a reference to a schema that doesn't exist.
- `"services": {"com.acme.OrdersService": [{"name": "create", "params": [{"name": "request",
  "type": "..."}], "returns": "..."}]}` for each provider class compiled with the app (not
  repositories, controllers or classes from libraries), with its public instance methods.

### Order
One step: the metadata, the CLI command, docs (cli.md and testing.md), CLI tests on fixed
metadata, and an e2e step that runs `marlin g test` on a generated app and runs its tests.

## Not doing
- Asserting response contents beyond the status and type: the generator doesn't know what a
  correct answer is. Echoed fields would be guesses that fail when a service normalizes them.
- Fuzzing, or tests generated at build time: the output is ordinary code the developer owns.
- Rewriting existing test methods, even when the route changed.
- Rate limits: when the generated tests call a limited route more times than its limit allows,
  the output says so instead of working around it.

## Consequences
- Adding a route and running `marlin g test c` gives it a success, validation and access test.
- Some generated tests are `@Disabled` with a reason; they need data only the developer knows.
- The metadata grows by the enums and services the app declares.

## As built
- **T1** is `cli/src/testgen.rs`, reached from `marlin g test` (and the MCP `marlin_generate` tool
  with `target`). It doesn't need a clean git tree, unlike the other kinds: it only adds test code.
  An existing class keeps its methods; added imports are merged into one sorted block, and a plain
  JUnit class (the template `marlin g s` writes) gets `@MarlinTest`.
- **T2**: test names are `<handler>Answers<status>`, `<handler>Rejects...<Field>`,
  `<handler>Answers401WithoutCredentials` and `<handler>Answers403ForOtherCallers`. Validation and
  access tests use example ids, since access and validation run before the handler.
- **T4**: `enums` and `services` are in the metadata; the OpenAPI builder adds each enum as a
  component schema, so the reference a field already had now resolves.
- Tried on a layered in-memory app (18 tests, all passing, none disabled) and on a Postgres app with
  security and an `@Roles` route (success, 400, 401 and 403 all passing). The e2e runs it in every
  layout and in the secured Postgres app.
