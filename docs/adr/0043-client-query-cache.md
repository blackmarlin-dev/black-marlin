# 0043. A query cache in the TypeScript client, with keys and invalidation from the backend

**Status:** accepted; built · **Date:** 2026-12-20 · **Builds on:** [0033](0033-typescript-client.md), [0040](0040-typescript-client-for-teams.md)

## Context
The generated client (`marlin ts-client`) calls the API with typed functions, retries, timeouts,
sign-in and a stale-client warning, but it keeps nothing. Frontends add a cache on top, most often
TanStack Query, SWR or RTK Query, and then write two things by hand that the backend already
knows:

- **Query keys**, such as `["orders", id]`. A key that differs between two screens shows two
  versions of the same data.
- **Invalidation**: after a change, which queries to refetch. A missing `invalidateQueries` shows
  stale data until the user reloads.

Marlin generates the client from the routes, their parameters and their types, so it can generate
both. The backend also has its own cache (`@Cached`, evicted by `@CacheEvict` on every instance),
and today the two don't meet: every refetch is a full response, even when nothing changed. API
responses default to `Cache-Control: no-store`, and ETags exist only for downloads.

## Decision
The client gets a query cache with what frontends need from TanStack Query, keyed and invalidated
from the backend's metadata. It stays one dependency-free file; framework bindings are generated
on request.

### The cache (framework-free, in the runtime)
- **Keys are generated** from the route and its parameters, plus the signed-in identity and
  tenant, so signing out or switching tenant never shows another user's data.
- **Queries:** shown from the cache, then revalidated in the background when stale (`staleTime`);
  identical requests in flight are shared; unused entries are dropped after `gcTime`; refetch on
  window focus, reconnect, or an interval; `enabled` for dependent queries; `select`,
  placeholder and initial data; prefetching; cancellation through the existing `AbortSignal`.
- **Mutations:** status and errors; optimistic updates rolled back on failure; a response that
  returns the changed record updates the matching `get` query directly.
- **Paging:** paged and infinite queries over the existing `Slice` type.
- **Later in the same cache:** persistence (local storage, IndexedDB, React Native storage) that's
  cleared when the API fingerprint changes; server-side rendering (dehydrate and hydrate);
  mutations queued while offline.
- Plain calls (`await api.orders.get({ id })`) keep working without the cache.

### Invalidation from the backend
- **By path, by default:** a POST, PUT, PATCH or DELETE under `/orders` marks the GET queries
  under `/orders` stale.
- **By tag, where paths don't say it:** `@Reads("orders")` and `@Changes("orders")` on routes
  (in marlin-annotations) go into the metadata, so `POST /checkout` can refresh orders and stock.
  The processor checks that every changed tag is read somewhere. Tags are declared rather than
  inferred: the processor sees annotations, not the calls from a controller into its services.
- `api.invalidate("orders")` for anything else.

### Bindings and TanStack
- `--react` generates `useQuery`, `useMutation` and `useInfiniteQuery` (with Suspense) on
  `useSyncExternalStore`. Vue composables, Svelte stores and Angular signals follow. React
  Native uses the React binding, with focus and reconnect taken from `AppState` and NetInfo.
- The client also exports TanStack-ready query options (key, function, tags), so teams that keep
  TanStack stop writing keys. Adopting Marlin's cache is never all or nothing.

### Meeting the backend cache
- **ETag and 304:** JSON GET responses carry an ETag (`marlin.http.etags`), and the client sends
  `If-None-Match` when it revalidates, so an unchanged answer is a 304 with no body. When the
  handler's result comes from `@Cached`, the entry's version is the ETag, so the server skips the
  database and the JSON.
- **Live invalidation:** when `@CacheEvict` or a `@Changes` route runs, the backend sends the tag,
  never the data, on a server-sent events stream. Open tabs refetch what reads it, so one user
  sees another's change without reloading. The stream is per tenant and only sends tags of
  routes the user may call. It rides on server-sent events in core ([ADR 0064](0064-server-sent-events.md)).

## Phases
1. The cache, generated keys, invalidation by path and tag, `--react`, the TanStack options.
2. Vue, Svelte and Angular bindings; persistence, server-side rendering and offline mutations.
3. ETags and 304s, tied to `@Cached`.
4. Live invalidation, on server-sent events (built in ADR 0064).

Tags change `marlin-metadata.json`, so `cli/src/metadata.rs` and the OpenAPI builder change with
them.

## Phase 1 as built
- **Backend:** `@Reads` and `@Changes` (marlin-annotations) on route methods or a `@Controller`.
  A controller's `@Reads` covers its GET routes and its `@Changes` the others.
  - Each route's tags go into the metadata as `"reads"` and `"changes"`, and into OpenAPI as
    `x-marlin-reads` and `x-marlin-changes`.
  - The build fails on `@Reads` on a route that isn't GET, `@Changes` on a GET, a tag that
    isn't a plain name, or either annotation on a class that isn't a controller.
  - A changed tag that no route reads is a warning, not an error, because a library's routes may
    read it.
- **The cache is its own file**, `cache.ts`. The client tells an optional `cache` link (in
  `ClientOptions`) about each change that succeeded, and calls `reset()` when the signed-in user
  changes. Bundlers leave the cache out unless the app imports `createCache`. Measured with
  esbuild, minified, on the e2e's tsshop app:
  - a client without the cache: 14.0 KB (5.4 KB gzipped), with no cache code in it;
  - with the cache and the React hooks: 21.0 KB (7.9 KB gzipped).
- **Keys** are the call's key (`[group, name, args]`, args with sorted keys) plus the cache's
  `scope()`, such as the tenant. Rather than putting the user in the key, the generated
  `tokens()` and `session()` clear the cache on signing in and out. Refreshing tokens and
  stepping up don't clear it.
- **Refreshing after a change:**
  - Paths: the change's path up to its first parameter contains the GET route's path.
  - Tags: the routes share a tag.
  - Answers: a PUT or PATCH of one record that returns it updates that record's GET query
    instead of refetching it. A POST's answer doesn't update anything, because it would replace
    a list with one record.
- **Queries:**
  - shared entries and requests;
  - `staleTime` (default 0) and `gcTime` (default 5 minutes);
  - refetch on focus and when the network comes back, with `cache.focus()` and
    `cache.online()` for React Native;
  - `refetchInterval`, `enabled`, `initialData` and `placeholderData`;
  - `fetch`, `prefetch`, `get`, `set` (which returns the old data, for rollback), `invalidate`
    (everything, a tag, a path or a call), `clear` and `entries()`;
  - infinite queries over `Slice`, whose refresh fetches as many pages as were shown.

  Timers are unref'd, so the cache doesn't keep a Node process alive.
- **React** (`--react`, saved as `ts-client.react` in marlin.yml): `createHooks(cache)` gives
  `useQuery` (with `select`), `useSuspenseQuery`, `useInfiniteQuery` and `useMutation`
  (`mutate`, `mutateAsync`, `onMutate`, `onSuccess`, `onError`, `onSettled`), on
  `useSyncExternalStore`.
  - Hooks rather than a provider, so there's no context to set up.
  - In a package, the hooks are a second entry (`<name>/react`) with React as a peer dependency.
- **TanStack:** each call has `route` and `options(args)`, which gives `queryKey`, `queryFn`
  and `meta` (path and tags). `tanstack(queryClient)` is a cache link that invalidates matching
  queries and clears on sign-in changes.
- The e2e runs the cache and a jsdom React component against a live app, beside the existing
  client checks.

## Phase 2 as built
- **Changes** run through `cache.mutation(call, options)`, which the bindings share: status
  (`idle`, `pending`, `paused`, `success`, `error`), `mutate` and `mutateAsync`, and the
  `onMutate`, `onSuccess`, `onError` and `onSettled` callbacks. The React hooks moved onto it.
- **Bindings**, each a file and a flag saved in marlin.yml like `--react`:
  - `--vue`: `createComposables(cache)` gives `useQuery`, `useInfiniteQuery` and `useMutation`
    returning refs. Arguments and options may be refs or getters, and the query follows the
    arguments' key. They stop in `onScopeDispose`.
  - `--svelte`: `createStores(cache)` gives `query`, `infinite` and `mutation` stores. They follow
    the store contract, so the file imports nothing from Svelte and the package has no peer.
    A store shares one subscription among its readers. In Svelte 5, `$derived(query(...))`
    makes it again when its arguments change.
  - `--angular`: `createSignals(cache)` gives `injectQuery`, `injectInfiniteQuery` and
    `injectMutation` returning signals. Arguments given as a function are followed with an
    `effect`, and `DestroyRef` stops them. Outside an injection context, pass `{ injector }`.
  - Vue and Angular are imported as namespaces (`vue.computed`, `ng.signal`), so every binding
    fits in the one-file client without names clashing.
  - In a package, each is its own entry (`<name>/vue`), with Vue 3.3+ or Angular 17+ as a peer.
- **Persistence:** `persist: { storage, key, maxAge }`, where storage is anything with
  `getItem`, `setItem` and `removeItem`, sync or async. `indexedDbStorage()` is in the cache file.
  - The client hands itself to the cache (`CacheLink.attach`), so the cache knows the API's
    fingerprint. Saved data carries it and isn't loaded once the API changes.
  - It also isn't loaded once older than `maxAge` (a day).
  - Synchronous storage is read during `createClient`, so the first render has the data.
    `cache.restored` resolves when async storage has been read; saving waits for it, so it
    never overwrites what's still being read.
  - It saves at most once a second. Signing in or out removes the saved data at once. Data
    cleared before async storage answered is dropped when it does.
  - Saved and hydrated queries keep their route and arguments. Changes refresh them before any
    query uses them, and the first query to use one adds its fetch.
- **Server-side rendering:** `dehydrate()` gives the JSON, text and optional queries that have
  data. `hydrate(state)` adds them without replacing newer data.
- **Offline changes:** `offline: "queue"` on the cache or a mutation.
  - A change made while offline (the browser's `offline` event, or `cache.online(false)` from
    React Native) waits as `paused`. Changes go in order once the network is back.
  - With `persist`, queued changes with a JSON body are saved, and the next load sends them
    through the client.
  - Signing in or out rejects what's queued. A change started before that, but not queued yet
    because `onMutate` was still running, is rejected too, so it's never sent for the next user.
  - A queued change the server refuses fails as it would have. One that can't reach the server
    because the network went again waits.
- The e2e runs persistence (sync, async and IndexedDB storage, through fake-indexeddb), a
  changed API, hydrate and the queue against the live app. It also renders a Vue component, a
  compiled Svelte 5 component and Angular signals (zoneless, in jsdom). A client-only bundle
  still has none of the cache's code.

## Phase 3 as built
- **ETags in core:** every `200` JSON answer to GET or HEAD gets an `ETag`, the first 128 bits
  of the body's SHA-256, unless the handler set one.
  - A matching `If-None-Match` (weak comparison, or `*`) turns it into a 304 with no body.
  - This happens after the route answers and before the request is logged, so logs, metrics
    and observers see the 304.
  - `marlin.http.etags: false` turns it off. Compression still makes the ETag weak.
  - `Cache-Control: no-store` stays the default: browsers keep nothing, and the client cache
    sends `If-None-Match` itself.
- **Tied to `@Cached`:** `ETags.offer(value, version)` (core) lets a module name the version of
  a value it hands out during a request.
  - When the route answers with that same object, the ETag is `"v<version>"`. A match is a 304
    before anything is written as JSON.
  - `CacheStore.getVersioned` gives an entry's version. A hit offers `<cache>.<version>`.
  - In memory, the version is a random part per store and a count of the values stored. In
    Redis, it's a hash of the stored JSON, the same on every instance. Other stores give none
    and get hashed ETags.
  - The miss that fills an entry has a hashed ETag, so a client downloads once more before its
    first 304.
  - The handler still runs, so the database is skipped only on a cache hit, as before. The
    ETag saves the download, and with `@Cached`, the JSON.
- **Client:** the cache sends the ETag of the data it has when it refreshes a query.
  - On a 304 it keeps the data and marks it fresh.
  - Data the cache changed itself (`set`, or a PUT's answer) has no ETag, so a 304 never keeps
    it.
  - ETags are saved with `persist` and carried by `dehydrate`.
  - The runtime passes a 304 to a request that sent `If-None-Match` through as a success
    without data. `.result()` shows the status.
- Tests:
  - the engine contract checks hashes, 304s, weak ETags, HEAD and offered versions on both
    engines, including that a 304 doesn't write the value;
  - marlin-cache checks a cached route end to end and both stores' versions (Redis in Docker);
  - the e2e checks a 200, a 304, a change and an optimistic `set` through the client.

## Phase 4 as built
- **The stream:** `LiveChanges` in core serves `GET /_marlin/changes` (under the global prefix)
  as server-sent events when `marlin.client.changes.enabled` is true. Off by default, so apps
  that don't use it have no route.
  - After a POST, PUT, PATCH or DELETE succeeds (2xx), its path up to the first parameter and its
    `@Changes` tags are sent as a `changes` event, `{ "path": "/orders", "tags": ["stock"] }`.
    Never the data or the arguments.
  - Paths and tags come from `marlin-metadata.json`, the same values the client is generated
    from, matched to routes by handler.
  - `liveChanges.publish(tags...)` sends tags from code outside routes. marlin-cache sends a
    cache's name when `@CacheEvict` runs, after the transaction commits.
  - Changes travel between instances on the app's `Broadcast`. A gap closes every stream, so
    clients reconnect and refresh everything.
- **Who hears what:** a stream remembers its caller and tenant when it opens.
  - Tags are filtered to those of GET routes the caller may call by their `@Roles`,
    `@Permission` and group rules (`AccessCheck.allows`). A path is sent only when one of those
    routes sits under it. A change with nothing left isn't sent.
  - Rules that need a request (`@Rule`, guards) aren't run; they can't be without one, and only
    names are sent.
  - The tenant is the app's `DataScope`. A change reaches streams of the same scope, and a change
    made `across-tenants` reaches every stream.
  - The caller and their access are taken once, at connect. Signing in or out reconnects.
- **Client:** `createCache({ live: true })` opens the stream when it's attached to a client.
  - A change marks the queries it affects stale, by tag, or by path for the queries under it, and
    refetches those in use. A fetch already running is dropped, since it may hold data from
    before the change.
  - After a reconnect, everything is invalidated, since changes may have been missed.
  - `reset()` (signing in and out) reopens the stream with the new credentials; `close()` stops
    it.
  - A 404 means the server has it off: a single console warning names the setting, and the cache
    works as before.
- Tests:
  - marlin-cache: a succeeded change and a failed one, an eviction, filtering by role and by
    tenant, and the route being absent when off;
  - the processor lets providers inject `LiveChanges`;
  - the e2e has a second client's checkout (by tag) and PUT (by path) refresh a live cache.

## Not doing
- A general state manager: the cache holds server data, not UI state.
- A normalized cache (one `Order` 7 updated everywhere it appears): responses are DTOs, not
  entities with known ids. Reconsider if tags prove too coarse.
- Devtools at first: `api.cache.entries()` lists what's cached; a panel can come later.

## Consequences
- Frontends get keys and invalidation they can't get wrong, which TanStack users write by hand.
- The runtime grows; phase 1 must measure the client's size and keep the cache out of bundles
  that don't use it.
- Wrong tags show stale data. The build check catches tags nobody reads, not tags that are
  missing.
- TanStack has years of edge cases. The docs present the cache as the part most apps need, and
  the TanStack options as the way to keep TanStack.
