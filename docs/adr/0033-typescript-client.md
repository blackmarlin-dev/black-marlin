# 0033. A TypeScript client generated from the app

**Status:** accepted, built · **Date:** 2026-12-19

## Context
A frontend that calls a Marlin API repeats what the backend already knows. Each route's path,
method and parameters get typed again by hand, or by an OpenAPI generator whose output nobody
wants to read. Validation rules are written twice, problem documents are parsed by hand, and
Bearer tokens, refreshes, CSRF headers and second-factor challenges are wired again in every app.
When the backend renames a field, nothing fails until a user clicks the button.

The build already records everything a client needs in `marlin-metadata.json`:
- every route's method, path, status, parameters, body record, media type (`application/json`,
  url-encoded or multipart) and return type;
- each route's access rule, idempotency and rate limit;
- each record's fields, with their constraints as JSON Schema keywords (`minLength`, `maximum`,
  `format: email`, `pattern`);
- the enums with their constants.

A rejected request answers RFC 9457 problem JSON, with `errors: [{ field, message }]` for
validation.

What others do:
- Supabase ships one client for every project, `supabase.from("users").select()`. It's typed
  from the database, not from the API, and its auth is Supabase's own.
- tRPC and Hono's RPC client infer types from the server's TypeScript, which a Java server
  doesn't have.
- openapi-typescript writes types only. openapi-generator writes whole SDKs, with Axios and one
  class per tag, that are hard to read and lag behind the spec.
- Orval and Kubb write React Query hooks from OpenAPI. That's useful, but it ties the client to
  one data-fetching library.

The user asked for one client that knows every endpoint, so a frontend calls
`api.users.findOne({ id })` or `api.get("/users/{id}", { id })` instead of writing fetch or Axios
calls. They also asked about a second client that talks to the backend over MCP.

## Decision

### W1. The command and its output
```bash
marlin ts-client --out ../web/src/api     # writes the client; remembered in marlin.yml
marlin ts-client --check                   # exits 1 when the written client is stale, for CI
```

```yaml
# marlin.yml
ts-client:
  out: ../web/src/api
```

The output is a folder of plain TypeScript, with no dependencies, that runs anywhere `fetch`
does: browsers, React Native, Node 18+, Deno and Bun.

| File | What's in it |
| --- | --- |
| `schemas.ts` | A type for each record and a union type for each enum, plus a validator per record built from its constraints |
| `routes.ts` | The route table: method, path, parameters, body kind, idempotency, what it returns |
| `client.ts` | `createClient(options)`, with grouped methods and typed path calls |
| `runtime.ts` | The runtime, about 400 lines: requests, errors, retries, auth, uploads |
| `index.ts` | Re-exports |

Each file starts with a header naming the app and saying it's generated and not to be edited.
`--check` compares the files with what it would write now. The runtime is copied into the folder, not
installed from npm, so a frontend never runs a client that doesn't match the API. Publishing it
as `@blackmarlin/client` on npm can come later, without changing the generated code's API.

### W2. Calls
```ts
import { createClient } from "./api";

const api = createClient({ baseUrl: "https://api.example.com" });

const order = await api.orders.findOne({ id });                // GET /orders/{id}
const page = await api.orders.list({ status: "PAID", limit: 20 });
const created = await api.orders.create({ body: { items, note } });
await api.orders.update({ id, body: { note } });

const same = await api.get("/orders/{id}", { id });            // typed by the route table
```

- Methods are grouped by controller (`OrdersController` becomes `api.orders`) and named after
  the handler. When two controllers have the same group name, the module name is added to tell
  them apart.
- Each call takes one object. Path and query parameters and headers are keys in it by name, and
  the body goes under `body`. Optional parameters are optional keys. A route with nothing to send
  takes no argument.
- `api.get/post/put/patch/delete(path, args)` accept only paths in the route table, checked by
  TypeScript, with the same argument and return types.
- Results are typed from the return type. `Optional<T>` becomes `T | null`, with `null` on 404.
  A `void` route returns `undefined`. A `Download` returns a `Blob`, and `{ raw: true }` gives
  the `Response`.
- Dates stay ISO strings, typed as `string` with the Java type named in a doc comment. Parsing
  them is left to the app, so the client never turns a date into the wrong time zone.

### W3. Errors and validation
- A call that fails rejects with `ApiError`. It has `status`, `title`, `detail`, `type`, the
  whole problem document, and `fields`, a map from each invalid field to its message.
  `ApiError.is(e, 409)` and `e.fields.email` read naturally in a form.
- When the server can't be reached, the call rejects with an `ApiError` with status 0 and
  `cause`.
- `.result()` on any call gives `{ ok, data, error, status, response }` without throwing, for
  code that would rather branch than catch.
- `api.schemas.CreateOrderRequest.validate(value)` checks a value against the same constraints
  the server's generated validator checks. It returns `{ ok: true }` or
  `{ ok: false, fields }`, in the shape `ApiError.fields` has, so a form can check before
  submitting and show server errors the same way. Calls validate their body before sending
  (`validate: false` turns that off). The server stays the authority.
- The messages match the server's (`is required`, `must have at most 254 characters`, or the
  constraint's own `message`). The JSON Schema keywords alone can't give that, since `@NotBlank`
  and `@NotEmpty` are both `minLength: 1`. So each field in the metadata also gets `checks`: its
  constraints as written, such as `[{ "check": "NotBlank" }, { "check": "Size", "max": 254 }]`,
  with `message` when one is set. The OpenAPI builder keeps reading the keywords.

### W4. Auth
Auth is generated only for apps that have the routes. It's found from the metadata (the
handlers of `marlin add accounts`' controller), not hard-coded, so moved or renamed routes still
work.

```ts
const api = createClient({ baseUrl, auth: tokens({ store: localStorage }) });   // apps, mobile
const api = createClient({ baseUrl, auth: session() });                         // browsers on the same site

const result = await api.auth.signIn({ email, password });
if (result.secondFactor) {
  await api.auth.completeSignIn({ code, method: result.secondFactor.methods[0] });
}
```

- `tokens()` sends `Authorization: Bearer`. On a 401 it refreshes once, with concurrent calls
  waiting for the same refresh, and repeats the call. When refreshing fails it clears the store
  and calls `onSignedOut`. The store can be any `{ get, set, remove }`, such as `localStorage`,
  `sessionStorage`, memory, or SecureStore on React Native.
- `session()` sends cookies (`credentials: "include"`), keeps the CSRF token the session routes
  return, and sends it as `X-CSRF-Token` on requests that change things.
- A second-factor challenge (`challenge` and `methods` instead of tokens) comes back as
  `result.secondFactor`. `completeSignIn` and `sendCode` finish it.
- A 401 with `error="insufficient_user_authentication"` (a `@SecondFactor(within)` route) calls
  `onStepUp`. When the app resolves it with a code, the client posts it to the step-up route and
  repeats the call.
- OAuth2 sign-in gets `api.auth.oauth2Url("google", { returnTo })` for the button's link, and
  `exchange(code)` for apps that use `mode=code`.

### W5. What the metadata adds
- **Idempotency.** An `@Idempotent` route gets an `Idempotency-Key` per call, a random UUID that
  retries reuse.
- **Retries.** Calls that are safe to repeat (GET, HEAD, and idempotent routes) are retried on a
  network error, 502, 503 and 504, and on 429 after its `Retry-After`. The default is two retries
  with backoff, configurable per client and per call. Other calls are never retried.
- **Forms and uploads.** A `@Form` route takes `File`, `Blob` or `{ uri, name, type }` (React
  Native) for its upload fields, and is sent as multipart or url-encoded, as the route reads it.
- **Paging.** A route that returns `Slice<T>` and takes a `cursor` query parameter gets
  `api.orders.list.pages(args)`, an async iterator that follows `next`. `Page<T>` is typed with
  its totals.
- **Timeouts and cancellation.** Every call takes `signal` (an `AbortSignal`) and `timeout`.
- **Interceptors.** `createClient({ onRequest, onResponse })` lets an app add headers, logging or
  tracing (`traceparent`), as marlin-client's interceptors do on the server side. `onError`
  sees each failed call once, after its retries, for a toast, a sign-out or error reporting.

### W6. Keeping it current
- In `marlin dev`, with `ts-client.out` set, the client is written again after each build whose
  metadata changed. A frontend running in Vite or Next reloads and TypeScript points at every
  call that broke.
- `marlin ts-client --check` in the backend's CI, or `npx tsc` in the frontend's, catches a
  stale or broken client before deploying.
- `marlin contract check` already covers calls between services. A frontend's calls are checked
  by TypeScript against the generated types.

### Order
1. W1, W2, W3 and W5 without auth: `checks` in the metadata (with a processor test and
   `cli/src/metadata.rs`), the generator in `cli/src/tsclient.rs` with the runtime as a
   template, Rust tests on fixed metadata, and an e2e step that type-checks the output with
   `tsc` and runs it with Node against a generated app (create, read, validation error,
   idempotent retry, paging).
2. W4: tokens, sessions, second factors, step-up and OAuth2 links, tested against a generated app
   with `marlin add accounts`.
3. W6, docs (a "Frontend client" guide), and the MCP tool `marlin_ts_client`.

## Not doing
- **MCP between the frontend and the backend.** MCP is for agents choosing tools at run time. A
  frontend knows its calls when it's built, and MCP would add a session protocol, JSON-RPC
  framing and a tool listing on every page, with no types or HTTP caching. What's useful is
  the other direction: exposing chosen routes as MCP tools so agents can call the API. That
  belongs with marlin-ai's `McpServer` and gets its own ADR.
- **Speed claims.** The client is `fetch` with a thin layer on top. It won't be called fast until
  `benchmarks/` measures it against hand-written fetch and Axios.
- **Chained calls** such as `api.products.add(p).products.getAll()`. They can be typed, with
  each call returning a promise that also carries the API, but the chain drops every result
  but the last (usually the new record's id is wanted), saves little over two `await`s, puts
  every route in each promise's autocomplete, and makes a failure in the middle harder to
  place. Reconsider if apps ask for it.
- **`.json()` on a call.** A call already resolves to parsed, typed data; `.result()` covers
  reading the status and the response.
- **Hooks for one data-fetching library** in the first version. Each method gets
  `.key(args)` for TanStack Query or SWR cache keys, and the docs show the pattern.
  Generated hooks can follow if apps ask.
- **Other languages.** Dart, Swift and Kotlin clients would use the same route table and can come
  later, one ADR each.
- **Reading OpenAPI.** The generator reads Marlin's metadata, which knows more than the OpenAPI
  document does: constraints as written, idempotency, access, slices and forms.

## Consequences
- A frontend gets every endpoint typed, validated and authenticated without writing a request by
  hand, and a renamed field fails its build.
- The generated folder is committed in the frontend's repository (or written by `marlin dev`) and
  changes with every API change, so the diff of an API change is visible to frontend reviewers.
- The runtime is code Marlin maintains: auth flows in it have to track marlin-accounts, and the
  e2e runs both together.

## As built (step 1)
- Steps 1 and 3 are built together: `checks` in the metadata, `marlin ts-client` in
  `cli/src/tsclient.rs` with the runtime in `cli/templates/ts-client/runtime.ts`, the refresh in
  `marlin dev` and `marlin build`, the MCP tool, and the "Frontend client" guide. Auth (W4) is
  step 2.
- `--check` compares each file with what the generator would write now, so there's no hash in
  the headers.
- Groups named like the client's own methods (`get`, `post`, `put`, `patch`, `delete`,
  `schemas`) become `<name>Routes`. Two controllers with the same name are told apart by their
  module.
- The e2e step creates an app with a payments controller, type-checks the client with `tsc
  --strict`, and runs it with Node against the app. Against the app it covers create, read,
  an empty Optional, a validation error with fields, a header, a 204, query limits,
  `.result()` and `onError`. Through a fake `fetch` it covers an idempotent retry and
  `pages()` following `next`. The Rust test on fixed metadata checks that `Slice` routes get
  `pages()`.
- `attempt(promise)` became `.result()` on each call, which also gives the status and the
  response.

## As built (step 2)
- **Sealed results are typed.** Sign-in, step-up and the OAuth2 exchange return sealed
  interfaces (`TokenSignIn` is `Tokens` or `SecondFactorRequired`), which the metadata didn't
  describe, so the client typed them `unknown`, and OpenAPI referred to schemas it never defined.
  The metadata gains `unions`: each sealed interface with the types it permits, whose schemas are
  collected too. OpenAPI makes each a `oneOf`, and the client a union type.
- **A second factor isn't reshaped.** A challenge comes back as the server sends it, so
  `"challenge" in result` tells it from tokens or a session, instead of a client-made
  `result.secondFactor`.
- **Routes are found by their types**, not by their handlers' names: refresh returns
  `Accounts.Tokens` and takes a body with only `refreshToken`; sign-out takes that body and
  returns nothing; step-up returns `Accounts.SignIn`; the CSRF route is a GET returning a record
  with `csrfToken`, and ending the session is the DELETE on its path. `auth.ts` is always written,
  saying so when there are no such routes, so a stale one can't linger.
- **Tokens are kept from any call that returns them** (`Auth.received`), which covers sign-in, a
  second factor, refresh, step-up and the OAuth2 exchange without wiring each. Refreshing happens
  shortly before expiry as well as after a 401, once for concurrent calls, and across tabs with
  Web Locks where the browser has them, because refresh tokens are single-use.
- **`onStepUp` is asked again after a wrong code**, with the error, up to five times.
- **OAuth2 links are `url(args, query)` on every call** rather than an `oauth2Url` helper: the
  provider route reads `mode` and `return_to` itself, and the same method gives any link.
- **CORS exposes `WWW-Authenticate` by default**, so a frontend on another origin can see a
  step-up challenge.
- The e2e generates a client for the app with accounts and OAuth2, starts it on a throwaway
  Postgres, and runs tokens (one refresh for five concurrent 401s, refresh before expiry, a
  refused refresh token signing out), a step-up with a wrong then a right code, a second factor at
  sign-in, and a session (the CSRF token, read again after a reload, renewed by a step-up, and
  sign-out).
- Everything in the Order is built.
