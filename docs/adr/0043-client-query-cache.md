# 0043. A query cache in the TypeScript client, with keys and invalidation from the backend

**Status:** accepted; phase 1 built · **Date:** 2026-12-20 · **Builds on:** [0033](0033-typescript-client.md), [0040](0040-typescript-client-for-teams.md)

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
