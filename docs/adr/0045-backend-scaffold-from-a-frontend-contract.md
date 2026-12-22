# 0045. A backend scaffold from the frontend's contract, and a contracts repository

**Status:** accepted; built (phases 1–4) · **Date:** 2026-12-20 · **Builds on:** [0032](0032-service-names-and-contracts.md), [0040](0040-typescript-client-for-teams.md)

## Context
Marlin's contracts go one way today: the backend is built, its metadata describes it, and the
frontend gets a typed client (`marlin ts-client`). In teams with separate frontend and backend
developers, the frontend often knows first what it needs. The screens are designed, and the
calls they make can be listed. Frontend developers now ask an AI tool to write that list from a
Figma file or from their code. The backend then rebuilds it by hand: routes, request and response
types, validation, access rules, errors and tables. Until it's done, the frontend mocks the API,
and the two drift.

The client is shared in four ways today: generated in the backend project, `--from` a running
app's `/_marlin/client.json`, `--from` a saved file, or `--package` for an npm registry. None of
them gives both sides one place where the API is requested, reviewed, published and versioned.

## Decision

### The contract
The frontend's contract is OpenAPI 3.1, which AI tools, design plugins and people already write,
with a few `x-marlin` keys for what OpenAPI doesn't say well: roles and permissions, tenancy,
unique fields, references between resources, and computed fields. `marlin contract prompt`
prints the rules and an example to give an AI tool, so the contract comes out in the right shape.

`marlin contract lint api-contract.yaml` checks it before anything is generated:
- routes whose response is the same resource under two names;
- lists without paging;
- routes with no security requirement (asked about, never made public silently);
- ids typed differently in different places.

### `marlin scaffold --from api-contract.yaml`
It generates everything the contract states:
- modules, controllers and routes exactly as requested;
- request and response records, with checks from the schema (`required`, `minLength`,
  `pattern`, `format: email`, ranges, enums);
- access rules from security requirements (`@Authenticated`, `@Roles`, `@Permission`); a route
  is `@Public` only when the contract says so (ADR 0015);
- the contract's error responses (404, 409, 422) as the problems the routes return;
- `Slice` for paged lists and `Upload` for files.

**Resources get their whole data layer.** A resource is a schema that the contract creates,
reads, lists, updates or deletes. Each resource becomes:
- an `@Table` record with **every field** in its schema, typed from the schema:
  - `uuid` becomes `uuid`, `date-time` becomes `timestamptz`, `integer` becomes `int` or `bigint`, `number` becomes `numeric`;
  - an enum becomes a `@Stored` enum;
  - `maxLength` becomes `varchar(n)`;
  - `required` becomes not null.
- its keys and markers:
  - a read-only `id` becomes the generated id;
  - read-only `createdAt` and `updatedAt` become the audit columns;
  - `x-marlin-unique` becomes `@Unique`;
  - a `customerId` that names another resource (or `x-marlin-references`) becomes a foreign key with an index;
  - tenancy becomes `@TenantId`.
- its nested data:
  - an array of objects becomes a child table with a foreign key, loaded by a result shape;
  - a single nested object becomes prefixed columns.
- a repository and a migration that creates all of it. The build's schema check verifies the migration, and it's reviewed before `marlin db migrate`.
- **working create, read, list, update and delete** in the service, mapping between the records and the table.

Fields marked computed stay out of the table, and the generated mapping names where to set them.
Routes that aren't plain create/read/update/delete, such as `POST /orders/{id}/cancel` or
`POST /checkout`, get a service method that answers 501 naming what to write ("OrdersService.cancel
isn't written yet: the contract expects an Order with status 200"). That's where the business
logic goes.

**The frontend can start on day one.** In the dev profile, a 501 stub answers with the contract's
example instead. The frontend runs against a real server, with the generated client, before the
logic exists.

**Running it again is safe.** A changed contract adds what's new. Code that exists is never
rewritten. Where it differs from the contract, the command lists the difference and the file.

### `marlin contract check --requested api-contract.yaml`
It extends the check from ADR 0032 to the frontend's contract. It fails in CI when the backend
doesn't serve what was asked: a missing route, or a field of another type. It also reports
progress ("23 of 31 routes written, 8 answer 501"). The backend can refuse part of a request.
`contract-exceptions.yaml` records each agreed difference with a reason, and both sides review
it.

### A contracts repository
`marlin contracts init` creates a git repository that the team shares. It doesn't replace the
existing ways of sharing the client; it adds one that needs no registry and no running server:

```text
acme-contracts/
  marlin-contracts.yml        # the APIs, who owns each, and which clients to generate
  orders-api/
    requested/api-contract.yaml   # the frontend's request; changed by pull request
    published/client.json         # what the backend serves; written by its CI
    published/openapi.json
    clients/ts/api.ts             # generated from published/, also by CI
    CHANGES.md                    # what each publish changed
```

- The backend's CI runs `marlin contracts publish` on its main branch, and with tags for
  releases. Publishing writes the contract and the generated clients, and adds what changed to
  `CHANGES.md`. A breaking change, such as a removed route or a newly required field, needs
  `--breaking "<why>"`, which goes into the log.
- The frontend takes `clients/ts/api.ts` from the repository, with or without the `marlin`
  binary, or runs `marlin ts-client --from <repo>#orders-api`. A git tag or a branch pins the
  version.
- Frontend developers propose API changes as pull requests to `requested/`. Backend developers
  review them there, and `contract check --requested` reads them from the same place.
- Services' contracts with each other (`services.<name>.contract`, ADR 0032) can point at it
  too, so one repository holds every API in the system.
- Access is the repository's own. No token or secret is written to it.

## Phases
1. The contract format, `contract prompt`, `contract lint`, and the scaffold of routes, records,
   access, errors and stubs with examples.
2. Resources: tables with every field, migrations, repositories and working create, read, list,
   update and delete.
3. `contract check --requested`, with progress and agreed exceptions.
4. The contracts repository: `contracts init`, `publish`, and `--from <repo>`.

## Consequences
- The backend starts from what the frontend needs, and spends its time on the business logic.
- The tables follow the frontend's view of the data. The backend developer reviews the migration
  before applying it, and can change the tables afterwards. Running the scaffold again doesn't
  undo that.
- The contract's quality limits the scaffold's. The lint and the review of pull requests to
  `requested/` are where a poor contract gets caught.
- `marlin migrate` from NestJS (on the roadmap) shares the generator with phase 1 and 2.
