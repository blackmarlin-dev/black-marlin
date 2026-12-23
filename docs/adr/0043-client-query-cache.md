# 0043. A query cache in the TypeScript client, with keys and invalidation from the backend

**Status:** proposed, before launch · **Date:** 2026-12-20 · **Builds on:** [0033](0033-typescript-client.md), [0040](0040-typescript-client-for-teams.md)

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
