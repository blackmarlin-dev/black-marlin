---
title: TypeScript client
---

# TypeScript client

`marlin ts-client` writes a TypeScript client for your API into a frontend. Every route becomes a
typed call. Every record becomes a type, with a validator that checks it the way the server does.
Errors arrive as one `ApiError` that a form can read field by field. The client is plain
TypeScript with no dependencies, so it runs anywhere `fetch` does: browsers, React Native,
Node 18+, Deno and Bun.

Use it for any TypeScript frontend of a Black Marlin API: a web app, a mobile app, a Node
service or a test. When the API changes, TypeScript marks every call the change broke.

## Quick start

From the backend project:

```bash
marlin ts-client --out ../web/src/api.ts   # the path is saved in marlin.yml
```

```text
Wrote ../web/src/api.ts: 4 routes.
Saved ts-client.out: ../web/src/api.ts in marlin.yml; `marlin dev` rewrites the
client when the API changes.
```

```ts
import { createClient } from "./api";

const api = createClient({ baseUrl: "https://api.example.com" });

const order = await api.orders.findOne({ id });
const created = await api.orders.create({
  body: { name: "Blue shoes", quantity: 1 },
});
const paid = await api.payments.list({ method: "CARD", limit: 20 });
```

The client is written from the compiled metadata, the file `marlin routes` reads. Run the
command again after changing the API, or keep `marlin dev` running: with `ts-client.out` in
`marlin.yml`, it writes the client again after each build that changed it.

```bash
marlin ts-client --check    # exits 1 when the client is out of date, for CI
marlin ts-client --react    # adds React hooks; or --vue, --svelte, --angular
```

## What's in the file

One file holds the runtime (requests, errors, retries, forms), a type per record and enum with
a validator for each record that has constraints, the route table, `createClient` and the `Api`
type, `tokens()` and `session()` when the app has sign-in routes, and the
[query cache](query-cache.md) with any framework bindings asked for.

Bundlers leave out what you don't import. Commit the file with the frontend, and don't edit
it: it says it's generated, and the next run replaces it. A record whose name the client uses
itself, such as `Problem` or `Client`, gets a `_` added (`Problem_`).

`--out` naming a folder instead (`--out ../web/src/api`) writes the same parts as separate files:

| File | What it has |
| --- | --- |
| `client.ts` | `createClient` and the `Api` type: a group per controller, a method per route |
| `schemas.ts` | A type per record and enum, and a validator per record with constraints |
| `routes.ts` | The route table: method, path, parameters, body, idempotency, result, cache tags |
| `auth.ts` | `tokens()` and `session()`, when the app has marlin-accounts' sign-in routes |
| `runtime.ts` | Requests, errors, retries and forms, the same in every client |
| `cache.ts` | The query cache and the TanStack link, the same in every client |
| `react.ts`, `vue.ts`, `svelte.ts`, `angular.ts` | With `--react` and the others: bindings over the cache |
| `index.ts` | What you import |

## Working in a team

When the backend and the frontend are different people or repositories, the frontend needs
neither the backend's code, nor Java, nor a build. It reads the API from a running app:

```bash
marlin ts-client --from https://staging.example.com --token-env CONTRACT_TOKEN \
  --out src/api.ts
```

The app serves what the client is made from at `/_marlin/client.json`: the routes, WebSockets,
records, enums and unions, without config keys, modules or access rules.

- In the `dev` profile it's on, with no token, so `--from http://localhost:6275` works against
  a backend developer's machine.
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
`build/classes/java/main/META-INF/marlin/marlin-metadata.json`. From a frontend folder,
`--out` is needed every time, so keep the command in a `package.json` script.

### When the API changes

Each build of the app has a fingerprint of its API: the routes, records, enums and unions the
client is made from. The client carries the fingerprint it was generated for, and the app sends
its own with every response, in the `Marlin-Api` header. When they differ, the client warns
once in the console. Its calls still go ahead: an older client often still works with a newer
API, and a mobile app in users' hands can't be regenerated anyway. To handle it yourself:

```ts
const api = createClient({
  baseUrl,
  onStaleApi: ({ client, server }) => report(`API changed: ${client} to ${server}`),
});
```

To catch it before it ships, run the same command with `--check` in the frontend's CI. It exits
1 when the committed client doesn't match the running app.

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
- `--react` adds the hooks as a second entry, `@acme/orders-api/react`, with React as a peer
  dependency. Apps that don't import it never load React through the client. `--vue` and
  `--angular` work the same way, with Vue 3.3+ or Angular 17+ as the peer. `--svelte` adds
  `@acme/orders-api/svelte`, which needs nothing from Svelte.

The frontend installs it and imports from it like the file:

```ts
import { createClient, type Order } from "@acme/orders-api";
```

After an upgrade, every call the API changed under is a type error, so it shows up in the
frontend's build, not in front of users.

Teams that share contracts in a Git repository generate from its published client with
`marlin ts-client --from <repository>#<api> --out src/api.ts`; see
[OpenAPI](openapi.md#share-contracts-in-a-git-repository).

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
res.status;                             // 201, or the error's status (0: unreachable)
res.response?.headers.get("Location");  // the response, when the server answered
```

`status`, `title`, `detail` and `type` come from the server's
[problem document](../overview/validation-and-binding.md#validating-request-bodies), and the
whole document is in `problem`. `fields` maps each invalid field to its message, with nested
fields named the way the server names them, such as `lines[0].quantity`. When the server can't
be reached or doesn't answer in time, `status` is 0 and `cause` says why.

### Errors a route declares

When a controller method lists an exception with an `@ErrorStatus` in its `throws`
([Your own exceptions](../overview/errors.md#your-own-exceptions)), the client exports it in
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

A route that reads a [`@Form` record](../techniques/files.md#uploads-and-forms) is sent the way
the route reads it, multipart or URL-encoded. Upload fields take a `File` or `Blob` in browsers,
or `{ uri, name, type }` in React Native.

## Signing in

When the app has the sign-in routes of
[`marlin add accounts`](../security/accounts.md#accounts-and-passwords), `auth.ts` has two
helpers. They find the routes by what they take and return, so moving or renaming the routes
doesn't break them.

### Tokens, for apps and mobile

```ts
import { createClient, tokens } from "./api";

const auth = tokens({
  store: localStorage,          // or sessionStorage, AsyncStorage; default: memory
  onSignedOut: () => router.push("/sign-in"),
});
const api = createClient({ baseUrl, auth });

await api.accounts.signIn({ body: { email, password } });  // the tokens are kept
await api.accounts.me();                     // sent as Authorization: Bearer
await auth.signOut();                        // ends the refresh token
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

With [`marlin add mfa`](../security/second-factors.md), an account with a second factor gets a
challenge instead of tokens or a session. `"challenge" in result` tells them apart:

```ts
const result = await api.accounts.signIn({ body: { email, password } });
if ("challenge" in result) {
  const code = await askForCode(result.methods);   // totp, email, sms or recovery
  await api.mfa.completeSignIn({
    body: { challenge: result.challenge!, method: "totp", code },
  });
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
[`marlin add oauth2`](../security/social-sign-in.md):

```tsx
<a href={api.oAuth2.start.url({ provider: "google" })}>Sign in with Google</a>
```

An app on another origin, or a mobile app, adds `mode: "code"` and its `return_to` address.
It then trades the one-time code it gets back for tokens:
`api.oAuth2.exchange({ body: { code } })`. `tokens()` keeps them.

### Other credentials

```ts
import { bearer, createClient } from "./api";

const api = createClient({ baseUrl, auth: bearer(() => localStorage.getItem("token")) });
```

`auth` takes any `{ apply(headers, method) }`. It can also set `credentials: "include"` for
cookies. `recover(response, problem, request)` can renew credentials after a 401 or 403 and send
the call again. `received(data, route)` sees what each call returned.

### Devices

When the backend has `marlin add devices`, the client identifies the device with no code in the
app: a random key in `localStorage`, sent as `X-Device-Id`, and the browser's details once per
page load. `createClient({ baseUrl, device: { appVersion: "2.4.0" } })` adds the app's version,
and `device: false` turns it off. React Native passes its own storage and details; see
[Devices](../security/devices-and-networks.md#devices).

## Event streams

A route that sends [server-sent events](../techniques/server-sent-events.md) gets a call that
takes handlers and returns a subscription. It reconnects with `Last-Event-ID` until you close
it:

```ts
const live = api.orderEvents.progress({ id }, {
  onEvent: (event) => setStatus(event.data),
});
live.close();
```

## WebSockets

Each [`@Socket`](../techniques/websockets.md) class gets a call under `api.sockets`, named after
the class without `Socket`. It opens the connection and returns the socket, typed both ways:
`send` takes the socket's `@OnMessage` types, and `on` the types it lists with `@Sends`:

```ts
const room = api.sockets.readingRoom({ topic: "java" });
const stop = room.on("shared", (link) => showLink(link.url, link.title));
room.on("error", (error) => showProblem(error.message, error.errors));
room.send("share", { url: "https://dev.java", title: "dev.java" });
stop();
room.close();
```

- The arguments are the query values `@OnOpen` reads; a missing required one throws a
  `TypeError` before connecting.
- Messages sent while it connects wait, and go once it's open.
- When the client signs in (`auth`), each connection gets a fresh single-use ticket from
  `POST /_marlin/socket-ticket`, since browsers can't send headers with a WebSocket. Signed out,
  it connects as nobody, which a `@Public` socket allows.
- It reconnects when the connection drops, waiting longer each time, up to 30 seconds, and at
  once with a new ticket when the token expired (4401). It stops for good on a close that
  reconnecting won't fix: 1000, 1003, 1007 to 1010, or 4400 to 4499 from `@OnOpen`.
- Signing in or out reconnects open sockets as the new user.

| Member | What it does |
| --- | --- |
| `state` | `connecting`, `open`, `reconnecting` or `closed` |
| `onState(handler)` / `onClose(handler)` | Each change of state; the final close, with its code and reason |
| `sendRaw(data)` / `onRaw(handler)` | Frames that aren't JSON envelopes, for `@OnText` and `@OnBinary` sockets |
| `close(code?, reason?)` | Closes it; it doesn't reconnect |
| `presence` | On a [`@Presence`](../techniques/presence.md) socket: `members(room?)`, `rooms()`, `onChange(handler)` and `setStatus(status)` |

The options are `reconnect: false`, a `signal` that closes it, and `WebSocket` for a runtime
without a global one.

An app with [`marlin add chat`](../techniques/chat.md) also gets `api.chat.live()`: the chat
socket, sending delivered receipts as messages arrive and catching up with `GET /chat/sync` on
every connect, with `read(conversationId, seq)` and `onSync(handler)`. See
[In the browser](../techniques/chat.md#in-the-browser).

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

`onRequest` and `onResponse` see every attempt, retries included. `onError` sees each call that
fails, once, after its retries, including bodies that failed their checks before sending. The
call still fails with the same error, so the code that made it can handle it too. `onStaleApi`
is described in [When the API changes](#when-the-api-changes).

## Without a bundler

The single file imports nothing. The folder's files import each other without extensions
(`./runtime`), which Vite, Next.js, webpack and React Native's Metro all resolve. To run either
in Node without a bundler, compile it with `tsc`, or use a runner such as `tsx`. The
[npm package](#as-an-npm-package) is JavaScript already and runs in Node as it is.

## Testing

`createClient` takes a `fetch`. Give it one that answers like the server, and frontend tests run
without a backend. This runs with Node's own test runner (`node --test`):

```ts
import { test } from "node:test";
import assert from "node:assert/strict";
import { createClient, errors, ApiError } from "./api.ts";

function answering(status: number, body: unknown): typeof fetch {
  const type = status < 400 ? "application/json" : "application/problem+json";
  return async () =>
    new Response(JSON.stringify(body), { status, headers: { "Content-Type": type } });
}

test("a missing order is OrderNotFound", async () => {
  const api = createClient({
    baseUrl: "http://api.test",
    fetch: answering(404, { status: 404, title: "Order not found" }),
  });
  await assert.rejects(
    api.orders.find({ id: "42" }),
    (e) => ApiError.is(e, errors.OrderNotFound),
  );
});

test("an invalid order is refused before it's sent", async () => {
  let sent = false;
  const api = createClient({
    baseUrl: "http://api.test",
    fetch: async () => { sent = true; return new Response("{}"); },
  });
  const result = await api.orders.create({ body: { name: "", quantity: 0 } }).result();
  assert.equal(sent, false);
  assert.equal(result.ok, false);
  // result.error.fields: { name: "must not be blank", quantity: "must be at least 1" }
});
```

For tests against the real backend, start it with `TestApp` on the Java side, or point
`baseUrl` at `marlin dev`. In CI, `marlin ts-client --check` keeps the committed client current.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| openapi-generator's `typescript-fetch`, from the springdoc spec | `@nestjs/swagger`, then openapi-generator, Orval or openapi-typescript | `marlin ts-client`, from the compiled metadata |
| A separate generator step and its runtime | A separate generator step and its runtime | One file, no dependencies |
| Validation stays on the server | `class-validator` rules on the server; the client rarely has them | The server's constraints and messages, checked before sending |
| Error bodies as untyped JSON | Error bodies as untyped JSON | `ApiError`, with `fields` and the route's own `errors` |
| Token refresh written by hand | Token refresh written by hand | `tokens()` and `session()` |

## When it fails

**`--check` exits 1.** The committed client isn't what the API gives now:

```text
The client in ../web/src/api.ts is out of date: ../web/src/api.ts. Run `marlin ts-client`
and commit the result.
```

**No `--out` from a frontend folder:**

```text
error: say where to write the client: `marlin ts-client --out ../web/src/api.ts`, a file
in your frontend. In a backend project it's kept in marlin.yml (ts-client.out), so later
runs and `marlin dev` need no --out.
```

**`--from` can't reach the app:**

```text
error: couldn't reach http://localhost:8099/_marlin/client.json: Failed to connect to
localhost port 8099 after 0 ms: Couldn't connect to server. Check the address, and that
the app is running: `marlin dev` serves the contract at http://localhost:6275, and other
profiles need marlin.client.contract.enabled: true.
```

**The console warns that the API changed.** The app was deployed with a different API than
the client was generated for. Generate the client again, or update the package:

```text
The API has changed since this client was generated (client 26cf370e0e8ad080, server
5d0e7b21c4a9). Generate it again with marlin ts-client, or update the package. Calls still
go ahead.
```

## Related pages

- [Query cache](query-cache.md): React, Vue, Svelte and Angular bindings, and refreshing after
  changes
- [OpenAPI](openapi.md): the same API as a document, and contract-first work
- [Errors](../overview/errors.md): the problem documents `ApiError` reads
- [Accounts](../security/accounts.md): the routes `tokens()` and `session()` use
