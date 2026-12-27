---
title: "Query cache: React, Vue, Svelte and Angular"
sidebar_label: Query cache
---

# Query cache: React, Vue, Svelte and Angular

Screens that show API data need it kept, shared between components, and refreshed after
changes. The [TypeScript client](typescript-client.md) has a cache for that, and React hooks,
Vue composables, Svelte stores and Angular signals over it. It knows what to refresh from the
backend itself: a change to `/orders` refreshes what reads `/orders`, with no query keys to
write by hand.

Use it in screens that read API data. It's opt-in: an app that doesn't import it doesn't bundle
it. A team already on TanStack Query can [keep it](#keeping-tanstack-query) and get the same
refreshing.

## Quick start

Write the client with your framework's bindings, from the backend project:

```bash
marlin ts-client --react    # or --vue, --svelte, --angular; saved in marlin.yml
```

Make the cache once, beside the client, and pass it to `createClient`:

```ts
import { createCache, createClient } from "./api";

export const cache = createCache();
export const api = createClient({ baseUrl: "https://api.example.com", cache });
```

```tsx
import { createHooks } from "./api/react";

export const { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation } =
  createHooks(cache);

function OrderPage({ id }: { id: string }) {
  const order = useQuery(api.orders.findOne, { id });
  const rename = useMutation(api.orders.update);
  if (order.status === "pending") return <Spinner />;
  if (order.status === "error") return <ErrorNotice error={order.error} />;
  return (
    <NameField
      value={order.data!.name}
      onSave={(name) => rename.mutate({ id, body: { name } })}
    />
  );
}
```

When `rename` succeeds, every query under `/orders` refreshes, so the page shows the new name.

## Queries and mutations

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

The React hooks sit on `useSyncExternalStore`. Without a framework, `cache.query(call, args)`
returns the same query: `get()` the state, `subscribe(listener)` to changes, and `refetch()`.
`cache.mutation(call)` does the same for a change.

## Vue, Svelte and Angular

The other bindings give the same queries and mutations in each framework's own form.

### Vue

`--vue` writes `vue.ts`. The composables return refs, and follow arguments given as a getter or
a ref. They stop watching when the component's scope ends.

```ts
import { createComposables } from "./api/vue";

export const { useQuery, useInfiniteQuery, useMutation } =
  createComposables(cache);
```

```vue
<script setup lang="ts">
const props = defineProps<{ id: string }>();
const { data: order, status } =
  useQuery(api.orders.findOne, () => ({ id: props.id }));
const rename = useMutation(api.orders.update);
</script>

<template>
  <p v-if="status === 'pending'">Loading…</p>
  <NameField
    v-else
    :value="order!.name"
    @save="(name) => rename.mutate({ id: props.id, body: { name } })"
  />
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
  <NameField
    value={$order.data.name}
    onsave={(name) => rename.mutate({ id, body: { name } })}
  />
{/if}
```

`$derived` makes the store again when `id` changes. Make `createStores(cache)` once, beside the
client, rather than in each component.

### Angular

`--angular` writes `angular.ts`, with signals. Call them in a constructor or a field initializer,
or pass `{ injector }` elsewhere. Arguments given as a function follow the signals they read,
and the query stops when the component is destroyed.

```ts
import { createSignals } from "./api/angular";

export const { injectQuery, injectInfiniteQuery, injectMutation } =
  createSignals(cache);

@Component({
  selector: "order-page",
  template: `
    @if (order.status() === "pending") { <p>Loading…</p> }
    @else {
      <name-field
        [value]="order.data()!.name"
        (save)="rename.mutate({ id: id(), body: { name: $event } })" />
    }
  `,
})
export class OrderPage {
  id = input.required<string>();
  order = injectQuery(api.orders.findOne, () => ({ id: this.id() }));
  rename = injectMutation(api.orders.update);
}
```

## What refreshes after a change

When a POST, PUT, PATCH or DELETE succeeds, through a mutation or a plain `await api...` call,
the client refreshes the queries it affects. Queries that are on screen fetch again; the others
are marked stale and fetch when next used.

- **By path:** a change under `/orders`, such as `PUT /orders/{id}` or `POST /orders/{id}/pay`,
  refreshes the GET routes under `/orders`.
- **By tag**, where paths don't say it: `@Changes` on the route that changes data, and `@Reads`
  on the routes that show it.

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

The rules above refresh what this tab changed. With `live`, the cache also hears what other
users, other tabs, jobs and message handlers change, and refreshes the queries it affects, so a
screen stays current without a reload:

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

- The backend sends each change's path and tags on a
  [server-sent event](../techniques/server-sent-events.md) stream at `/_marlin/changes`, never
  the data. The cache refetches what it shows, with the user's own access.
- A POST, PUT, PATCH or DELETE that succeeds is sent with its path and its `@Changes` tags, by
  the rules above. So is the name of a cache that `@CacheEvict` evicts, as a tag: name the tag
  after the cache, as in `@Cached("stock")` and `@Reads("stock")`, and evictions refresh it too.
- From code outside a route, such as a job, inject `LiveChanges` and call
  `liveChanges.publish("stock")`.
- Each user hears only the tags and paths of GET routes their roles and permissions let them
  call, and only their own tenant's changes. A change made inside `tenants.acrossTenants(...)`
  goes to every tenant.
- With several instances, changes travel between them on the app's broadcast (Redis, with
  `marlin add redis`). If the broadcast misses messages, the streams close; clients reconnect
  and refresh everything they show, as they do after any reconnect.
- Signing in and out reconnects the stream as the new user. `cache.close()` stops it, such as
  at the end of a test. Leave `live` off in a server render's cache.

### Optimistic updates

`cache.set` replaces cached data and returns what was there, to put back if the change fails:

```ts
const rename = useMutation(api.orders.update, {
  onMutate: ({ id, body }) =>
    cache.set(api.orders.findOne, { id }, (order) => ({ ...order!, ...body })),
  onError: (_error, { id }, before) => {
    if (before) cache.set(api.orders.findOne, { id }, before);
  },
});
```

### Unchanged data

When the cache refreshes a query that has data, it sends back the data's `ETag`. When nothing
changed, the server answers 304 without a body, and the query keeps its data, fresh again.
Marlin sends ETags on JSON answers to GET [by default](../fundamentals/servers.md#etags), and
when the answer is a `@Cached` result, the 304 skips writing the JSON too.

Data changed in the cache, by `cache.set` or a PUT's answer, isn't the server's any more, so
it's fetched in full next time. Plain calls can do the same by hand:

```ts
const answer = await api.orders
  .findOne({ id }, { headers: { "If-None-Match": etag } })
  .result();
if (answer.status === 304) {
  // unchanged: keep what you have
}
```

## Configuration

| Option of `createCache` | Default | What it does |
| --- | --- | --- |
| `staleTime` | `0` | Milliseconds data stays fresh before a refresh |
| `gcTime` | `300000` | Milliseconds an unused query is kept |
| `scope` | none | Part of every key, such as the tenant |
| `listen` | `true` with a window | Refresh on window focus and when the network comes back |
| `persist` | off | Keep data across reloads (below) |
| `offline` | `"fail"` | `"queue"` holds changes made offline (below) |
| `live` | `false` | Refresh after changes made elsewhere (above) |

### Keeping data across reloads

With `persist`, the cache saves its data, so a reload or an app restart shows the last data at
once while it refreshes:

```ts
export const cache = createCache({ persist: { storage: localStorage } });
```

- `storage` is anything with `getItem`, `setItem` and `removeItem`: `localStorage`,
  `sessionStorage`, React Native's AsyncStorage, or `indexedDbStorage()` from the client, for
  more than localStorage holds.
- `localStorage` answers at once, so the first render already has the data. Storage that
  answers later fills the cache when it does; `await cache.restored` before the first render to
  wait.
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
export const cache = createCache({
  offline: "queue",
  persist: { storage: localStorage },
});
const rename = useMutation(api.orders.update); // status "paused" while it waits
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

## Testing

The cache works without a framework, so its rules can be tested in Node with a fake `fetch`,
as in the [client's tests](typescript-client.md#testing):

```ts
import { test } from "node:test";
import assert from "node:assert/strict";
import { createCache, createClient } from "./api.ts";

test("creating an order refreshes the orders it shows", async () => {
  let reads = 0;
  const cache = createCache({ staleTime: 60_000, listen: false });
  const api = createClient({
    baseUrl: "http://api.test",
    cache,
    fetch: async (input, init) => {
      const { method } = new Request(input, init);
      if (method === "GET") reads++;
      const order = { id: "1", name: "Blue shoes", quantity: 1, status: "OPEN" };
      return Response.json(order, { status: method === "POST" ? 201 : 200 });
    },
  });

  await cache.fetch(api.orders.find, { id: "1" });
  await cache.fetch(api.orders.find, { id: "1" });
  assert.equal(reads, 1); // fresh, so it came from the cache

  await api.orders.create({ body: { name: "Red shoes", quantity: 2 } });
  await cache.fetch(api.orders.find, { id: "1" });
  assert.equal(reads, 2); // POST /orders made /orders/{id} stale
});
```

Components are tested the way your framework tests them, with the same fake `fetch`. With
`live`, call `cache.close()` at the end of each test.

## Coming from Spring Boot or NestJS

Neither has a frontend cache of its own; the comparison is with what teams add.

| TanStack Query, SWR, Apollo | Black Marlin |
| --- | --- |
| Query keys written by hand | Keys from the call and its arguments |
| `invalidateQueries` after each mutation | Refreshed from the route's path and `@Changes` tags |
| Server push wired by hand | `live: true` and `marlin.client.changes.enabled` |
| Per-framework packages | Bindings written with the client, `--react` and the others |

## When it fails

**`live` warns once in the console and doesn't refresh.** The backend has the change stream
off. Set `marlin.client.changes.enabled: true` in its config; until then the cache refreshes
only after this tab's changes.

**A screen doesn't refresh after a change.** The change's path isn't under the screen's GET
route, and no tag joins them. Add `@Changes("stock")` to the route that changes it and
`@Reads("stock")` to the route that shows it.

**The build warns about a tag.** A `@Changes` tag that no route `@Reads` is usually a typo in
one of the two.

**Saved data doesn't appear after a reload.** It's dropped when the API changed since it was
saved, when it's older than `maxAge`, and when the user signed in or out.

## Related pages

- [TypeScript client](typescript-client.md): calls, errors and signing in
- [Server-sent events](../techniques/server-sent-events.md): the stream behind `live`
- [Caching](../data/caching.md): `@Cached`, and evictions as tags
- [Servers](../fundamentals/servers.md#etags): ETags and 304
