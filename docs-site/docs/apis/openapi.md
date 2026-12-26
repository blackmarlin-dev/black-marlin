---
title: "OpenAPI: contracts and scaffolding"
sidebar_label: OpenAPI
---

# OpenAPI: contracts and scaffolding

Black Marlin can scaffold a backend from an OpenAPI 3.1 contract, compare a compiled backend with
the frontend's requested API, and share published API metadata through a Git repository. This is
the current CLI workflow described by ADR 0045.

## Write and check the requested API

Ask `marlin contract prompt` for the rules and a starter example to give an AI tool or use while
writing the contract. Save the result as JSON or YAML, then lint it:

```bash
marlin contract prompt
marlin contract lint api-contract.yaml
```

The linter checks the contract shape and consistency, including explicit security for every route,
required path parameters, unique operation IDs, consistent ID types, and paging on collection GET
routes. It also checks that creates and replacements provide required resource fields unless the
server supplies them.

Declare route access in OpenAPI `security`. Use `security: []` to make a route public. For generated
role and permission rules, add `x-marlin-roles` and `x-marlin-permissions` to the operation:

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

Use `x-marlin-unique`, `x-marlin-index`, `x-marlin-references`, `x-marlin-tenant`, and
`x-marlin-computed` on schema properties when the data layer needs those rules. The linter catches
contract issues; it does not prove that the generated business behavior matches the product's
intent.

## Scaffold the backend

Run a preview first, then apply it:

```bash
marlin scaffold --from api-contract.yaml --dry-run
marlin scaffold --from api-contract.yaml
```

Scaffolding creates and registers controllers, request and response records, route parameters,
access annotations, and service methods. Supported schema constraints such as email format,
string length, integer bounds, and patterns become validation annotations. CRUD-shaped resources also get
tables, repositories, and a migration; when needed, the command adds the Postgres capability.
Review the generated migration and run `marlin db sync` so the build checks the entities against
the database schema.

How fields map to columns:

- An array of strings, UUIDs or integers becomes a Postgres array column (`text[]`, `uuid[]`,
  `integer[]` or `bigint[]`).
- An array of objects becomes a child table.
- An inline enum gets a named enum type, also inside an array. A field `genres` on `Book` becomes
  `BookGenre`.
- Any other list or map is stored as `jsonb`, in a record nested in the entity
  (`@Json GenresJson genres`), because `@Json` stores records and classes. The service wraps and
  unwraps it, so the API still sends a plain list or map.
- `page` and `size` query parameters page the list, which answers either a plain array or an
  `{items, page, size, total}` object.
- `x-marlin-references` becomes a foreign key when the target is a CRUD resource in the same
  contract. Otherwise the scaffold notes that no foreign key was generated.

Existing files are kept. On a later run, files that differ from the generated version are reported
for manual review. The scaffold does not replace edits to generated source.

Custom service operations are marked as contract stubs. If a success response includes a JSON
example, the stub can return it in the `dev` profile while business logic is being written.
Unfinished stubs return 501 and name the service method to implement.

Scaffolding currently uses the first successful response for each operation. Other OpenAPI
responses, including declared error responses, are not generated into controller behavior yet.
Implement those responses in the service or controller and keep this limitation in mind when
reviewing the scaffold.

## Check backend progress against the contract

From the backend project, compare the compiled app with a local requested contract:

```bash
marlin contract check --requested api-contract.yaml
```

The command reports how many requested routes are served, which routes still answer 501, and
route, parameter, request, or response mismatches. It exits with an error when required parts do
not match.

It also warns when the contract lists a 4xx answer that a served route won't give. A route gives
the statuses of the exceptions its method declares in `throws`
([Your own exceptions](../overview/errors.md#your-own-exceptions)), plus the ones Marlin
answers on its own: 400, 405, 406, 409, 413 and 415, 401 and 403 when the route isn't public,
422 when it's idempotent, and 429 when it's rate limited. A warning doesn't fail the check, since
an exception thrown deeper in a service can still answer that status.

An agreed route difference can be recorded in a sibling `contract-exceptions.yaml`. Exceptions
name a method, path, and reason; a matching exception suppresses that operation's reported
mismatches. A stale exception fails the check, so remove it after the route is aligned:

```yaml
exceptions:
  - method: POST
    path: /orders/{id}/cancel
    reason: The cancellation route is deferred until the billing API supports refunds.
```

## Share contracts with a Git repository

Initialize a shared repository from its own folder:

```bash
cd ../api-contracts
marlin contracts init
```

This creates `marlin-contracts.yml` and initializes Git if needed. Frontend developers can keep
requested contracts under `<api>/requested/api-contract.yaml`. Backend teams publish their
compiled API and generated client from the backend project:

```bash
marlin contracts publish --repository ../api-contracts --version 1.4.0
```

The command writes published OpenAPI and client metadata, a single-file TypeScript client, and an
entry in `<api>/CHANGES.md`. It leaves the requested contract for the frontend team to maintain.
The version defaults to `app.version`, then the Gradle project version. A detected breaking change
stops publishing until it is reviewed and explained with `--breaking` and an explicit `--version`:

```bash
marlin contracts publish --repository ../api-contracts \
  --version 2.0.0 --breaking "Removed the legacy search route"
```

You can set `contracts.repository` in `marlin.yml` to avoid passing `--repository` each time. Git
publishing and access control remain the team's responsibility.

`contract lint`, `contract check --requested`, and `ts-client --from` accept a local repository or
a Git URL followed by `#<api>`. Add `@<branch>` or `@<tag>` to read a pinned revision. The API name
is the key under `apis` in `marlin-contracts.yml`:

```bash
marlin contract lint ../api-contracts#orders-api
marlin contract check --requested ../api-contracts#orders-api
marlin ts-client --from ../api-contracts#orders-api --out ../web/src/api.ts
```

The requested contract feeds `lint` and `check --requested`; `ts-client --from` reads the published
client metadata. See the [frontend client guide](typescript-client.md) for the generated client and
the [CLI reference](../cli/overview.md) for the other contract commands.
