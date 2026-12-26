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
marlin ts-client --react                    # also React hooks over the query cache (or --vue, --svelte, --angular)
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
type, `tokens()` and `session()` when the app has marlin-accounts' sign-in routes, the query
cache, and with `--react`, `--vue`, `--svelte` or `--angular` that framework's bindings over it.
Bundlers leave out what you don't import.

Commit it with the frontend. Don't edit it: it says it's generated, and the next run replaces
it. A record whose name is taken by the client itself, such as `Problem` or `Client`, gets a `_`
added (`Problem_`).

`--out` naming a folder instead (`--out ../web/src/api`) writes the same parts as separate files:

| File | What it has |
| --- | --- |
| `client.ts` | `createClient` and the `Api` type: a group per controller, a method per route |
| `schemas.ts` | A type per record and enum, and a validator per record with constraints |
| `routes.ts` | The route table: method, path, parameters, body, idempotency, result, cache tags |
| `auth.ts` | `tokens()` and `session()`, when the app has marlin-accounts' sign-in routes |
| `runtime.ts` | Requests, errors, retries and forms, the same in every client |
| `cache.ts` | The query cache and the TanStack link, the same in every client |
| `react.ts` | With `--react`: hooks over the cache |
| `vue.ts` | With `--vue`: composables over the cache |
| `svelte.ts` | With `--svelte`: stores over the cache |
| `angular.ts` | With `--angular`: signals over the cache |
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

For teams that keep requested contracts and published clients in a shared Git repository, generate
from its published client metadata with
`marlin ts-client --from <repository>#<api> --out src/api.ts`. See
[API contracts and scaffolding](openapi.md#share-contracts-with-a-git-repository) for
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
[problem document](../overview/validation-and-binding.md#validating-request-bodies), and the whole document is in `problem`.
`fields` maps each invalid field to its message, with nested fields named the way the server names them, such as `lines[0].quantity`.
When the server can't be reached or doesn't answer in time, `status` is 0 and `cause` says why.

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

A route that reads a [`@Form` record](../techniques/files.md#uploads-and-forms) is sent the way the route reads
it, multipart or URL-encoded. Upload fields take a `File` or `Blob` in browsers, or
`{ uri, name, type }` in React Native.

## Signing in

When the app has the sign-in routes of
[`marlin add accounts`](../security/accounts.md#accounts-and-passwords), `auth.ts` has two helpers. They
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

With [`marlin add mfa`](../security/second-factors.md), an account with a second factor gets a
challenge instead of tokens or a session. `"challenge" in result` tells them apart:

```ts
const result = await api.accounts.signIn({ body: { email, password } });
if ("challenge" in result) {
  const code = await askForCode(result.methods);            // totp, email, sms or recovery
  await api.mfa.completeSignIn({ body: { challenge: result.challenge!, method: "totp", code } });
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

### Devices

When the backend has `marlin add devices`, the generated client identifies the device to it
without any code in the app. It makes a random key the first time, keeps it in `localStorage`
(in memory where there's none) and sends it as `X-Device-Id` on every request. Once per page
load it also sends what it can find in the browser: platform, browser, OS, language and timezone.
The backend's [devices](../security/devices-and-networks.md#devices) routes are typed calls like any others.

```ts
const api = createClient({ baseUrl, device: { appVersion: "2.4.0" } });
const devices = await api.devices.list();
```

React Native has no `localStorage` and the browser's details aren't there, so pass storage and
the native details, here from `react-native-device-info`:

```ts
import AsyncStorage from "@react-native-async-storage/async-storage";
import DeviceInfo from "react-native-device-info";
import { Platform } from "react-native";

const api = createClient({
  baseUrl,
  device: {
    storage: AsyncStorage,
    appVersion: DeviceInfo.getVersion(),
    info: async () => ({
      platform: Platform.OS,
      osVersion: DeviceInfo.getSystemVersion(),
      model: DeviceInfo.getModel(),
      manufacturer: await DeviceInfo.getManufacturer(),
      emulator: await DeviceInfo.isEmulator(),
    }),
  },
});
```

`device: false` sends neither header. The key isn't a secret and proves nothing on its own: it
tells the account's devices apart, and the server keeps only its hash.

## The query cache

Screens that show API data need it kept, shared and refreshed after changes. The client has a
cache for that, keyed and refreshed from what the backend knows. It's opt-in: apps that don't
import it don't bundle it.

```ts
import { createCache, createClient } from "./api";

export const cache = createCache();
export const api = createClient({ baseUrl: "https://api.example.com", cache });
```

### React

`--react` also writes `react.ts`, with hooks over the cache. The setting is saved in `marlin.yml`
like the folder. `--vue`, `--svelte` and `--angular`, below, work the same way, and a project
can have more than one.

```bash
marlin ts-client --react
```

```tsx
import { createHooks } from "./api/react";

export const { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation } = createHooks(cache);

function OrderPage({ id }: { id: string }) {
  const order = useQuery(api.orders.findOne, { id });
  const rename = useMutation(api.orders.update);
  if (order.status === "pending") return <Spinner />;
  if (order.status === "error") return <ErrorNotice error={order.error} />;
  return <NameField value={order.data!.name} onSave={(name) => rename.mutate({ id, body: { name } })} />;
}
```

- **Queries** show what's cached at once and refresh in the background when the data is stale.
  It's stale immediately by default; set `staleTime`, on the cache or per query, to keep data
  fresh for longer.
- Components that ask for the same call and arguments share one request and one entry.
- Queries refresh when the window gets focus again and when the network comes back. In React
  Native, call `cache.focus()` from `AppState` and `cache.online()` from NetInfo.
- Query options: `enabled: false` waits, such as until an id is known. `refetchInterval` polls.
  `select` picks part of the data. `initialData` and `placeholderData` fill the gap before the
  first answer.
- Queries nobody uses are dropped after `gcTime` (5 minutes by default).
- `useSuspenseQuery` suspends until there's data, for a `<Suspense>` boundary.
- `useInfiniteQuery` reads a paged route: it gives `items`, `hasNext` and `fetchNext()`.
- **Mutations** have `status`, `data` and `error`. `mutate` reports errors to `error`, while
  `mutateAsync` rejects. `onMutate`, `onSuccess`, `onError` and `onSettled` run around the call.

The hooks sit on `useSyncExternalStore`. Without a framework, `cache.query(call, args)` returns
the same query: `get()` the state, `subscribe(listener)` to changes, and `refetch()`.
`cache.mutation(call)` does the same for a change.

### Vue

`--vue` writes `vue.ts`. The composables return refs, and follow arguments given as a getter or a
ref. They stop watching when the component's scope ends.

```ts
import { createComposables } from "./api/vue";

export const { useQuery, useInfiniteQuery, useMutation } = createComposables(cache);
```

```vue
<script setup lang="ts">
const props = defineProps<{ id: string }>();
const { data: order, status } = useQuery(api.orders.findOne, () => ({ id: props.id }));
const rename = useMutation(api.orders.update);
</script>

<template>
  <p v-if="status === 'pending'">Loading…</p>
  <NameField v-else :value="order!.name" @save="(name) => rename.mutate({ id: props.id, body: { name } })" />
</template>
```

### Svelte

`--svelte` writes `svelte.ts`, with stores that follow Svelte's store contract, so it needs
nothing from Svelte itself. Read them with `$`:

```svelte
<script>
  import { createStores } from "./api/svelte";
  const { query, mutation } = createStores(cache);

  let { id } = $props();
  const order = $derived(query(api.orders.findOne, { id }));
  const rename = mutation(api.orders.update);
</script>

{#if $order.status === "pending"}
  <p>Loading…</p>
{:else}
  <NameField value={$order.data.name} onsave={(name) => rename.mutate({ id, body: { name } })} />
{/if}
```

`$derived` makes the store again when `id` changes. Make `createStores(cache)` once, beside the
client, rather than in each component.

### Angular

`--angular` writes `angular.ts`, with signals. Call them in a constructor or a field initializer,
or pass `{ injector }` elsewhere. Arguments given as a function follow the signals they read, and
the query stops when the component is destroyed.

```ts
import { createSignals } from "./api/angular";

export const { injectQuery, injectInfiniteQuery, injectMutation } = createSignals(cache);

@Component({
  selector: "order-page",
  template: `
    @if (order.status() === "pending") { <p>Loading…</p> }
    @else { <name-field [value]="order.data()!.name" (save)="rename.mutate({ id: id(), body: { name: $event } })" /> }
  `,
})
export class OrderPage {
  id = input.required<string>();
  order = injectQuery(api.orders.findOne, () => ({ id: this.id() }));
  rename = injectMutation(api.orders.update);
}
```

### What refreshes after a change

When a POST, PUT, PATCH or DELETE succeeds, through the hooks or a plain `await api...` call, the
client refreshes the queries it affects. Queries that are on screen fetch again; the others are
marked stale and fetch when next used.

- **By path:** a change under `/orders`, such as `PUT /orders/{id}` or `POST /orders/{id}/pay`,
  refreshes the GET routes under `/orders`.
- **By tag**, where paths don't say it: `@Changes` on the route that changes data, and `@Reads` on
  the routes that show it.

  ```java
  @Post("/checkout")
  @Changes({"orders", "stock"})
  public Receipt checkout(@Body Cart cart) { ... }

  @Get("/stock/{sku}")
  @Reads("stock")
  public Stock stock(@Param String sku) { ... }
  ```

  The build warns about a changed tag that no route reads, which is usually a typo.
- **From the answer:** a PUT or PATCH of one record that returns the record updates that
  record's query directly, without fetching it again.
- **By hand:** `cache.invalidate("stock")` (a tag), `cache.invalidate("/orders")` (a path), or
  `cache.invalidate(api.orders.findOne)` (every query of a call).

Signing in and out with the generated `tokens()` or `session()` clears the cache, so one user
never sees another's data. For tenants, put the tenant in every key with
`createCache({ scope: () => tenantId })`, and call `cache.clear()` when it changes.

### Changes made elsewhere

The rules above refresh what this tab changed. With `live`, the cache also hears what other users,
other tabs, jobs and message handlers change, and refreshes the queries it affects, so a screen
stays current without a reload:

```ts
export const cache = createCache({ live: true });
```

```yaml
# The backend's application.yml
marlin:
  client:
    changes:
      enabled: true
```

- The backend sends each change's path and tags on a [server-sent event](../techniques/server-sent-events.md)
  stream at `/_marlin/changes`, never the data. The cache refetches what it shows, with the
  user's own access.
- A POST, PUT, PATCH or DELETE that succeeds is sent with its path and its `@Changes` tags, by the
  rules above. So is the name of a cache that `@CacheEvict` evicts, as a tag: name the tag after
  the cache, as in `@Cached("stock")` and `@Reads("stock")`, and evictions refresh it too.
- From code outside a route, such as a job, inject `LiveChanges` and call
  `liveChanges.publish("stock")`.
- Each user hears only the tags and paths of GET routes their roles and permissions let them
  call, and only their own tenant's changes. A change made inside `tenants.acrossTenants(...)`
  goes to every tenant.
- With several instances, changes travel between them on the app's broadcast (Redis, with
  `marlin add redis`). If the broadcast misses messages, the streams close; clients reconnect and
  refresh everything they show, as they do after any reconnect.
- Signing in and out reconnects the stream as the new user. `cache.close()` stops it, such as at
  the end of a test. Leave `live` off in a server render's cache.
- When the backend has it off, the cache warns once in the console and refreshes as it did
  without `live`.

### Optimistic updates

`cache.set` replaces cached data and returns what was there, to put back if the change fails:

```ts
const rename = useMutation(api.orders.update, {
  onMutate: ({ id, body }) => cache.set(api.orders.findOne, { id }, (order) => ({ ...order!, ...body })),
  onError: (_error, { id }, before) => {
    if (before) cache.set(api.orders.findOne, { id }, before);
  },
});
```

### Unchanged data

When the cache refreshes a query that has data, it sends back the data's `ETag`. When nothing
changed, the server answers 304 without a body, and the query keeps its data, fresh again. Marlin
sends ETags on JSON answers to GET [by default](../fundamentals/servers.md#etags), and when the answer is a
`@Cached` result, the 304 skips writing the JSON too.

Data changed in the cache, by `cache.set` or a PUT's answer, isn't the server's any more, so it's
fetched in full next time. Plain calls can do the same by hand:

```ts
const answer = await api.orders.findOne({ id }, { headers: { "If-None-Match": etag } }).result();
if (answer.status === 304) {
  // unchanged: keep what you have
}
```

### Keeping data across reloads

With `persist`, the cache saves its data, so a reload or an app restart shows the last data at
once while it refreshes:

```ts
export const cache = createCache({ persist: { storage: localStorage } });
```

- `storage` is anything with `getItem`, `setItem` and `removeItem`: `localStorage`,
  `sessionStorage`, React Native's AsyncStorage, or `indexedDbStorage()` from the client, for more
  than localStorage holds.
- `localStorage` answers at once, so the first render already has the data. Storage that answers
  later fills the cache when it does; `await cache.restored` before the first render to wait.
- Saved data is dropped when it's older than `maxAge` (a day by default), and when the API has
  changed since it was saved, so the app never reads data in an old shape.
- Signing in and out with `tokens()` or `session()` removes the saved data at once.
- It saves at most once a second, and needs the cache passed to `createClient`.

The saved data is the user's API data, in plain text in the browser's storage. Leave `persist`
off for data that shouldn't stay on a shared device.

### Server-side rendering

On the server, make a cache per request, fetch what the page needs, and send its data with the
page. In the browser, start the cache from it:

```ts
// On the server, per request
const cache = createCache();
const api = createClient({ baseUrl, cache });
await cache.prefetch(api.orders.findOne, { id });
const state = cache.dehydrate(); // put it in the page as JSON

// In the browser
cache.hydrate(state);
```

The browser's queries show the server's data at once and refresh when it's stale, as with any
cached data. `hydrate` never replaces data the browser already has that's newer. A cache with a
`scope` needs the same scope on both sides.

### Changes made offline

With `offline: "queue"`, a change made while offline waits, with the status `"paused"`, and is
sent when the network comes back, in the order they were made:

```ts
export const cache = createCache({ offline: "queue", persist: { storage: localStorage } });
const rename = useMutation(api.orders.update); // rename.status is "paused" while it waits
cache.queued(); // what's waiting, such as to show "2 changes not sent"
```

- Set it on the cache, or per mutation with `{ offline: "queue" }` or `{ offline: "fail" }`.
  Without it, a change is sent at once and fails if the network is gone.
- Browsers say when they go offline and come back. In React Native, call `cache.online(false)`
  and `cache.online()` from NetInfo.
- With `persist`, queued changes are saved too, and a reload sends them.
- Signing in or out drops what's queued, with an error for each change: it was the last user's.
- A queued change the server refuses fails like any other. One that can't reach the server
  because the network went away again waits for the next time.

### Keeping TanStack Query

Teams that use TanStack Query can keep it. Each call gives TanStack options with the key, the
fetch and the route's path and tags. `tanstack(queryClient)` then refreshes queries after
changes, by the same rules:

```ts
import { QueryClient, useQuery } from "@tanstack/react-query";
import { createClient, tanstack } from "./api";

const queryClient = new QueryClient();
const api = createClient({ baseUrl, cache: tanstack(queryClient) });

useQuery(api.orders.findOne.options({ id }));
```

`key(args)` gives just the key, for SWR or anything else.

## Event streams

A route that sends [server-sent events](../techniques/server-sent-events.md) gets a call that takes handlers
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
