---
title: Frontend client
---

# Frontend client

`marlin ts-client` writes a TypeScript client for your API into a frontend. Every route becomes a
typed call. Every record becomes a type, with a validator that checks it the way the server does.
Errors arrive as one `ApiError` that a form can read field by field. The client is plain
TypeScript with no dependencies, so it runs anywhere `fetch` does: browsers, React Native,
Node 18+, Deno and Bun.

```bash
marlin ts-client --out ../web/src/api.ts   # write it; the path is saved in marlin.yml
marlin ts-client --check                    # exit 1 when the written client is out of date (CI)
```

```ts
import { createClient } from "./api";

const api = createClient({ baseUrl: "https://api.example.com" });

const order = await api.orders.findOne({ id });
const created = await api.orders.create({ body: { name: "Blue shoes" } });
const paid = await api.payments.list({ method: "CARD", limit: 20 });
```

The client is written from the compiled metadata, the same file `marlin routes` reads. Rerun
the command after changing the API, or keep `marlin dev` running: with `ts-client.out` in
`marlin.yml`, it writes the client again after each build that changed it. TypeScript then marks
every call the change broke.

## What's in the file

One file holds the runtime (requests, errors, retries, forms), a type per record and enum with a
validator for each record that has constraints, the route table, `createClient` and the `Api`
type, and `tokens()` and `session()` when the app has marlin-accounts' sign-in routes. Bundlers
leave out what you don't import.

Commit it with the frontend. Don't edit it: it says it's generated, and the next run replaces
it. A record whose name is taken by the client itself, such as `Problem` or `Client`, gets a `_`
added (`Problem_`).

`--out` naming a folder instead (`--out ../web/src/api`) writes the same parts as separate files:

| File | What it has |
| --- | --- |
| `client.ts` | `createClient` and the `Api` type: a group per controller, a method per route |
| `schemas.ts` | A type per record and enum, and a validator per record with constraints |
| `routes.ts` | The route table: method, path, parameters, body, idempotency, result |
| `auth.ts` | `tokens()` and `session()`, when the app has marlin-accounts' sign-in routes |
| `runtime.ts` | Requests, errors, retries and forms, the same in every client |
| `index.ts` | What you import |

## Working in a team

When the backend and the frontend are different people, or different repositories, the frontend
doesn't need the backend's code, Java or a build. It reads the API from a running app:

```bash
marlin ts-client --from https://staging.example.com --token-env CONTRACT_TOKEN --out src/api.ts
marlin ts-client --from https://staging.example.com --token-env CONTRACT_TOKEN --out src/api.ts --check   # in CI
```

The app serves what the client is made from at `/_marlin/client.json`: the routes, records,
enums and unions, without config keys, modules or access rules.

- In the `dev` profile it's on, with no token, so `--from http://localhost:6275` works against a
  backend developer's machine.
- Elsewhere it's off. Staging turns it on with a token, since it lists every route:

  ```yaml
  # application-staging.yml
  marlin:
    client:
      contract:
        enabled: true
        token: ${CLIENT_CONTRACT_TOKEN}
  ```

  Without the token the app doesn't start, and asked without it, the contract answers 401.
- `--token-env` names the environment variable holding the token, so it stays out of shell
  history and CI logs.

`--from` also takes a file: the contract saved from a running app, or the backend's
`build/classes/java/main/META-INF/marlin/marlin-metadata.json`. Run from a frontend folder,
`--out` is needed every time, so keep the command in a `package.json` script:

```json
{ "scripts": { "api": "marlin ts-client --from https://staging.example.com --token-env CONTRACT_TOKEN --out src/api.ts" } }
```

### When the API changes

Each build of the app has a fingerprint of its API: the routes, records, enums and unions the
client is made from. The client carries the fingerprint it was generated for, and the app sends
its own with every response, in the `Marlin-Api` header. When they differ, the client warns
once in the console. Its calls still go ahead: an older client often still works with a newer
API, and a mobile app in users' hands can't be regenerated anyway. To handle it yourself:

```ts
const api = createClient({
  baseUrl,
  onStaleApi: ({ client, server }) => report(`API changed: client ${client}, server ${server}`),
});
```

To catch it before it ships, run `--check` in the frontend's CI. It exits 1 when the committed
client doesn't match the running app:

```bash
marlin ts-client --from https://staging.example.com --token-env CONTRACT_TOKEN --out src/api.ts --check
```

### As an npm package

When several frontends use one API, or the frontend team would rather `npm i` a client than
generate one, the backend's CI publishes it:

```bash
marlin ts-client --package @acme/orders-api --out build/client
npm publish build/client
```

The folder holds `package.json`, `index.js` and `index.d.ts`: the same client as the `.ts` file,
already compiled, so the frontend needs neither Marlin nor a TypeScript build step for it. The
package is an ES module with `"sideEffects": false`, so bundlers drop what isn't used.

- The version is the app's: `app.version` in the config, or else `version` in
  `build.gradle.kts`. `--version 1.4.0-beta.1` sets another.
- Marlin doesn't publish. The registry token belongs to CI, with `npm publish`.
- `--package` works with `--from` too, to package the API of a running app.
- `--check` with the same flags exits 1 when the package in the folder is out of date.

The frontend installs it and imports from it like the file:

```ts
import { createClient, type Order } from "@acme/orders-api";
```

After an upgrade, every call the API changed under is a type error, so it shows up in the
frontend's build, not in front of users.

For teams that keep requested contracts and published clients in a shared Git repository, generate
from its published client metadata with
`marlin ts-client --from <repository>#<api> --out src/api.ts`. See
[API contracts and scaffolding](api-contracts.md#share-contracts-with-a-git-repository) for
repository setup and versioned references.

## Calls

`OrdersController` becomes `api.orders`, and each handler a method with its own name. When two
controllers would get the same name, the module's name is put in front.

Each call takes one object. Path parameters, query parameters and headers are keys in it by
their names, and the body goes under `body`:

```ts
await api.orders.update({ id, body: { name: "Red shoes" } });
await api.payments.pay({ "X-Tenant": "acme", body: { method: "CARD", lines } });
await api.orders.findAll();                       // nothing to send, no argument
```

Results are typed from what the handler returns:

| Java | TypeScript |
| --- | --- |
| a record or enum | its type from `schemas.ts` |
| `List<T>`, `Set<T>` | `T[]` |
| `Optional<T>` | `T \| null`; `null` when it's empty or the route answers 404 |
| `Slice<T>` | `Slice<T>`, with `pages()` (below) |
| `Download` | `Blob` |
| `void`, or `@Status(204)` | `undefined` |
| `Instant`, `LocalDate`, `UUID` | `string`, as JSON sends them |

Dates stay ISO strings, so the client never turns one into the wrong time zone. Parse them where
you show them.

The same routes can be called by path, checked by TypeScript against the route table:

```ts
const order = await api.get("/orders/{id}", { id });
```

Every call takes options as its second argument: `signal` (an `AbortSignal`), `timeout` in
milliseconds, `headers`, `retries` and `validate`.

## Errors

A call that fails rejects with `ApiError`:

```ts
import { ApiError } from "./api";

try {
  await api.orders.create({ body: form });
} catch (e) {
  if (ApiError.is(e, 400)) setErrors(e.fields);     // { name: "must not be blank" }
  else if (ApiError.is(e, 409)) showConflict(e.detail);
  else throw e;
}

```

For code that would rather branch than catch, `.result()` on any call gives how it ended,
without throwing:

```ts
const res = await api.orders.create({ body: form }).result();
if (res.ok) {
  goTo(`/orders/${res.data.id}`);
} else {
  setErrors(res.error.fields);
}
res.status;                                 // 201, or the error's status (0 when unreachable)
res.response?.headers.get("Location");      // the response, when the server answered
```

`status`, `title`, `detail` and `type` come from the server's
[problem document](../core/validation-and-binding.md#validating-request-bodies), and the whole document is in `problem`.
`fields` maps each invalid field to its message, with nested fields named the way the server names them, such as `lines[0].quantity`.
When the server can't be reached or doesn't answer in time, `status` is 0 and `cause` says why.

### Errors a route declares

When a controller method lists an exception with an `@ErrorStatus` in its `throws`
([Your own exceptions](../core/error-handling.md#your-own-exceptions)), the client exports it in
`errors`, and the call's comment names it. `ApiError.is` matches one by its status, and by its
type or title when it has one:

```ts
import { ApiError, errors } from "./api";

try {
  await api.orders.find({ id });
} catch (e) {
  if (ApiError.is(e, errors.OrderNotFound)) showMissing();   // 404 "Order not found"
  else throw e;
}
```

An exception that an `ErrorMapper` answers isn't in `errors`, since the mapper decides its
status when it runs. Match it by status instead.

## Validation

Each request body is checked before it's sent, against the same constraints the server checks,
with the same messages. An invalid body rejects with a 400 `ApiError` and nothing is sent. The
server still checks everything; checking first only saves the round trip.

The validators work on their own, for a form that checks as the user types:

```ts
const result = api.schemas.CreateOrderRequest.validate(values);
if (!result.ok) setErrors(result.fields);
```

Pass `{ validate: false }` to a call, or to `createClient`, to skip the check.

## Retries and idempotency

GET and HEAD calls are retried after a network error, 502, 503 or 504, and after 429 once its
`Retry-After` has passed. The default is two retries with backoff; set `retries` on the client
or on a call. A route marked `@Idempotent` gets an `Idempotency-Key` on each call, and its
retries send the same key, so the server applies the call once. Other calls are never retried.

## Paging

A route that returns `Slice<T>` and takes a `cursor` query parameter gets `pages()`, which
follows `next` until there's none:

```ts
for await (const page of api.orders.list.pages({ status: "PAID" })) {
  render(page.items);
}
```

## Forms and uploads

A route that reads a [`@Form` record](files.md#uploads-and-forms) is sent the way the route reads
it, multipart or URL-encoded. Upload fields take a `File` or `Blob` in browsers, or
`{ uri, name, type }` in React Native.

## Signing in

When the app has the sign-in routes of
[`marlin add accounts`](security.md#accounts-and-passwords), `auth.ts` has two helpers. They
find the routes by what they take and return, so moving or renaming the routes doesn't break
them.

### Tokens, for apps and mobile

```ts
import { createClient, tokens } from "./api";

const auth = tokens({
  store: localStorage,                     // or sessionStorage, AsyncStorage; default: memory
  onSignedOut: () => router.push("/sign-in"),
});
const api = createClient({ baseUrl, auth });

await api.accounts.signIn({ body: { email, password } });   // the tokens are kept
await api.accounts.me();                                     // sent as Authorization: Bearer
await auth.signOut();                                        // ends the refresh token, forgets both
```

- Any call that returns tokens keeps them: sign-in, a second factor, refresh, step-up, or an
  OAuth2 exchange.
- An access token is refreshed shortly before it expires, and after a 401. Calls made at the same
  time wait for one refresh. In browsers with Web Locks, other tabs wait for it too, because a
  refresh token works only once.
- When the server refuses the refresh token, the client forgets the tokens and calls
  `onSignedOut`.

### A session cookie, for browsers

```ts
import { createClient, session } from "./api";

const auth = session({ onSignedOut: () => router.push("/sign-in") });
const api = createClient({ baseUrl, auth });

await api.accounts.startSession({ body: { email, password } });
await api.orders.create({ body: order });    // the cookie, and X-CSRF-Token
await auth.signOut();                        // ends the session
```

The cookie is `HttpOnly`, out of JavaScript's reach. The CSRF token from the session routes goes
with each request that changes things. After a page reload it's read again from the session
route. On another site than the API, also set `marlin.cors.credentials` and the cookie's
`same-site: none`.

### Second factors

An account with a second factor gets a challenge instead of tokens or a session.
`"challenge" in result` tells them apart:

```ts
const result = await api.accounts.signIn({ body: { email, password } });
if ("challenge" in result) {
  const code = await askForCode(result.methods);            // totp, email, sms or recovery
  await api.accounts.completeSignIn({ body: { challenge: result.challenge!, method: "totp", code } });
}
```

### Step-up

A route with `@SecondFactor(within = ...)` answers 401 when the last second factor is too old.
Give `onStepUp` to either helper. When it resolves with a code, the client confirms the code and
sends the call again. After a wrong code it's asked again, with the `error`. Resolve with `null`
to give up, and the call fails with its 401.

```ts
const auth = tokens({
  store: localStorage,
  onStepUp: async ({ error }) => {
    const code = await openCodeDialog({ error: error?.fields.code ?? error?.detail });
    return code ? { method: "totp", code } : null;
  },
});
```

### Sign-in with a provider

Every call has `url(args, query)`, the route's address, for a link the browser opens. With
[`marlin add oauth2`](security.md#sign-in-with-google-github-and-others):

```ts
<a href={api.oAuth2.start.url({ provider: "google" })}>Sign in with Google</a>
```

An app on another origin, or a mobile app, adds `mode: "code"` and its `return_to` address.
It then trades the one-time code it gets back for tokens: `api.oAuth2.exchange({ body: { code } })`.
`tokens()` keeps them.

### Other credentials

```ts
import { bearer, createClient } from "./api";

const api = createClient({ baseUrl, auth: bearer(() => localStorage.getItem("token")) });
```

`auth` takes any `{ apply(headers, method) }`. It can also set `credentials: "include"` for
cookies. `recover(response, problem, request)` can renew credentials after a 401 or 403 and send
the call again. `received(data, route)` sees what each call returned.

## Caching libraries

Each method has `key(args)`, a stable cache key for TanStack Query or SWR:

```ts
useQuery({ queryKey: api.orders.findOne.key({ id }), queryFn: () => api.orders.findOne({ id }) });
```

## Event streams

A route that sends [server-sent events](server-sent-events.md) gets a call that takes handlers
and returns a subscription. It reconnects with `Last-Event-ID` until you close it:

```ts
const live = api.orderEvents.progress({ id }, { onEvent: (event) => setStatus(event.data) });
live.close();
```

## Hooks into every call

```ts
const api = createClient({
  baseUrl,
  headers: () => ({ "Accept-Language": i18n.language }),
  onRequest: (request) => request.headers.set("traceparent", currentTrace()),
  onResponse: (response, request) => log(request.method, request.url, response.status),
  onError: (error, call) => {
    if (error.status === 0) toast("You're offline");
    report(`${call.method} ${call.path}`, error);
  },
});
```

`onStaleApi` is told once when the server's API isn't the one the client was generated for
([when the API changes](#when-the-api-changes)). `onRequest` and `onResponse` see every attempt, retries included. `onError` sees each call that
fails, once, after its retries, including bodies that failed their checks before sending. The
call still fails with the same error, so the code that made it can handle it too.

## Without a bundler

The single file imports nothing. The folder's files import each other without extensions
(`./runtime`), which Vite, Next.js, webpack and React Native's Metro all resolve. To run either in
Node without a bundler, compile it with `tsc`, or use a runner such as `tsx`. The
[npm package](#as-an-npm-package) is JavaScript already and runs in Node as it is.
