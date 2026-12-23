// The query cache of a client written by `marlin ts-client` (ADR 0043): queries kept and shared,
// refreshed when they go stale, and refreshed after the changes that affect them, by path and by
// the routes' @Reads and @Changes tags. It's the same in every generated client; don't edit it.
// Nothing here is bundled unless the app imports createCache or tanstack.
import type { CacheLink, CallOptions, Client, EventSubscription, Result, RouteDef, Slice } from "./runtime";

/** A generated call the cache can run: `api.orders.findOne`. */
export interface Queryable<A, R> {
  (args: A, options?: CallOptions): Promise<R>;
  key(args?: A): readonly unknown[];
  readonly route: RouteDef;
}

/** Where a query is: its data, its error, and whether it's fetching or stale. */
export interface QueryState<T> {
  /** The data, or undefined before the first answer. Kept while refetching and after an error. */
  data: T | undefined;
  /** The last fetch's error, until a fetch succeeds. Usually an ApiError. */
  error: unknown;
  /** "pending" until the first answer, then "success" or "error". */
  status: "pending" | "success" | "error";
  /** A fetch is running, the first or a refresh. */
  fetching: boolean;
  /** The data is older than staleTime, or a change affected it; it's refetched when next used. */
  stale: boolean;
  /** Milliseconds since 1970 of the last answer, or 0. */
  updatedAt: number;
}

export interface QueryOptions<T> {
  /** false: don't fetch yet, such as until an id is known. Default true. */
  enabled?: boolean;
  /** Milliseconds the data stays fresh, so it isn't refetched. Default: the cache's (0). */
  staleTime?: number;
  /** Refetch this often, in milliseconds, while the query is used. */
  refetchInterval?: number;
  /** Refetch stale data when the window gets focus again. Default true. */
  refetchOnFocus?: boolean;
  /** Refetch stale data when the network comes back. Default true. */
  refetchOnReconnect?: boolean;
  /** Data to start with, kept as if it had been fetched (at `updatedAt` 0, so it's stale). */
  initialData?: T;
  /** Data to show until the first answer, never kept. */
  placeholderData?: T;
}

/** A query's state and the means to watch it, as framework bindings use it. */
export interface Query<T> {
  /** The state now: the same object until it changes. */
  get(): QueryState<T>;
  /** Watches the state; the first watcher fetches if the data is stale. Returns the unwatch. */
  subscribe(listener: () => void): () => void;
  /** Fetches again now; resolves to the data, or undefined if the fetch failed. */
  refetch(): Promise<T | undefined>;
  /** Changes the options, such as enabling a query that waited for an id. */
  setOptions(options: QueryOptions<T>): void;
}

/** The pages of an infinite query, oldest first. */
export interface InfiniteState<T> extends QueryState<Slice<T>[]> {
  /** Every item of every page, in order. */
  items: T[];
  /** Whether there's a next page. */
  hasNext: boolean;
}

export interface InfiniteQuery<T> extends Query<Slice<T>[]> {
  get(): InfiniteState<T>;
  /** Fetches the next page and appends it. */
  fetchNext(): Promise<void>;
}

/** A change the cache can run: any generated call, or a function that calls several. */
export type Mutable<A, R> = ((args: A, options?: CallOptions) => Promise<R>) & { readonly route?: RouteDef };

export interface MutationOptions<A, R, C = unknown> {
  /** Runs before the call, such as an optimistic `cache.set`; what it returns is the context. */
  onMutate?(args: A): C | Promise<C>;
  onSuccess?(data: R, args: A, context: C | undefined): void | Promise<void>;
  /** Runs when the call fails, such as to put back what `onMutate` replaced. */
  onError?(error: unknown, args: A, context: C | undefined): void | Promise<void>;
  onSettled?(data: R | undefined, error: unknown, args: A, context: C | undefined): void | Promise<void>;
  /**
   * While offline: "queue" keeps the change and sends it when the network is back, in order;
   * "fail" sends it at once, so it fails if the network is gone. Default: the cache's `offline` ("fail").
   */
  offline?: "queue" | "fail";
}

/** Where a change is. */
export interface MutationState<R> {
  /** "paused" while it waits, offline, to be sent. */
  status: "idle" | "pending" | "paused" | "success" | "error";
  data: R | undefined;
  error: unknown;
}

/** A change and the means to watch it, as framework bindings use it. */
export interface Mutation<A, R, C = unknown> {
  /** The state now: the same object until it changes. */
  get(): MutationState<R>;
  subscribe(listener: () => void): () => void;
  /** Runs the change. Errors go to the state and `onError`, not to the caller. */
  mutate(args: A): void;
  /** Runs the change and resolves to its answer, or rejects with its error. */
  mutateAsync(args: A): Promise<R>;
  /** Back to "idle". */
  reset(): void;
  setOptions(options: MutationOptions<A, R, C>): void;
}

/**
 * Where saved data is kept: `localStorage`, `sessionStorage`, React Native's AsyncStorage, or
 * `indexedDbStorage()` for more than localStorage holds.
 */
export interface PersistStorage {
  getItem(key: string): string | null | undefined | Promise<string | null | undefined>;
  setItem(key: string, value: string): unknown;
  removeItem(key: string): unknown;
}

export interface PersistOptions {
  storage: PersistStorage;
  /** The storage key. Default "marlin-cache". */
  key?: string;
  /** Milliseconds saved data is kept; older data isn't loaded. Default 86400000 (a day). */
  maxAge?: number;
}

/** A query's data as it's saved and sent from a server render. */
export interface DehydratedQuery {
  id: string;
  key: readonly unknown[];
  route: RouteDef;
  args: Record<string, unknown>;
  data: unknown;
  updatedAt: number;
  /** The server's ETag for the data, sent back when it's revalidated. */
  etag?: string | null;
}

/** The cache's data, for server-side rendering: `cache.dehydrate()` on the server, `cache.hydrate(state)` in the browser. */
export interface DehydratedCache {
  queries: DehydratedQuery[];
}

export interface CacheOptions {
  /** Milliseconds data stays fresh. Default 0: shown from the cache, then refreshed. */
  staleTime?: number;
  /** Milliseconds an unused query is kept. Default 300000 (5 minutes). */
  gcTime?: number;
  /**
   * Part of every key, such as the tenant: `scope: () => tenant.id`. Queries of another scope
   * are other entries. Signing in and out clears the cache already.
   */
  scope?: () => string | null | undefined;
  /**
   * Listen to the window's focus and the network coming back. Default true where there's a
   * window. In React Native, call `cache.focus()` from AppState and `cache.online()` from NetInfo.
   */
  listen?: boolean;
  /**
   * Keep the cache's data, and changes waiting to be sent, across reloads:
   * `persist: { storage: localStorage }`. The client clears it when the signed-in user changes,
   * and it isn't loaded once the API has changed. Needs the cache passed to createClient.
   */
  persist?: PersistOptions;
  /** What changes do while offline, unless they say: "queue" or "fail" (default). See MutationOptions. */
  offline?: "queue" | "fail";
  /**
   * Refresh what's on screen when anyone changes it, not only this tab: the cache listens on the
   * server's stream of changes (`marlin.client.changes.enabled: true`) and refetches the queries a
   * change affects. Needs the cache passed to createClient. Off by default; `close()` stops it.
   */
  live?: boolean;
}

/** The query cache: pass it to createClient({ cache }) so changes refresh what they affect. */
export interface QueryCache extends CacheLink {
  /** A query for a call and its arguments, sharing one entry with every other query of them. */
  query<A, R>(call: Queryable<A, R>, args: A, options?: QueryOptions<R>): Query<R>;
  /** The pages of a paged call, fetched one after another with `fetchNext()`. */
  infinite<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">,
                                                     options?: QueryOptions<Slice<T>[]>): InfiniteQuery<T>;
  /** The data, fresh from the cache or fetched (shared with a fetch already running). */
  fetch<A, R>(call: Queryable<A, R>, args: A, options?: { staleTime?: number }): Promise<R>;
  /** Fetches into the cache ahead of time, such as on hover; fresh data isn't fetched again. */
  prefetch<A, R>(call: Queryable<A, R>, args: A, options?: { staleTime?: number }): Promise<void>;
  /** The cached data, or undefined. */
  get<A, R>(call: Queryable<A, R>, args: A): R | undefined;
  /**
   * Replaces the cached data, such as for an optimistic update, and returns what was there, to
   * put back if the change fails: `const before = cache.set(api.orders.findOne, { id }, (o) => ({ ...o, status: "PAID" }))`.
   */
  set<A, R>(call: Queryable<A, R>, args: A, data: R | ((current: R | undefined) => R)): R | undefined;
  /**
   * Marks queries stale and refetches the ones in use: everything; a tag, such as "orders"; a
   * path and what's under it, such as "/orders"; or every query of a call.
   */
  invalidate(target?: string | Queryable<never, unknown>): void;
  /** Forgets every query, and the saved data; queries in use fetch again. */
  clear(): void;
  /** Stops listening for live changes, such as when a test or a server render is done. */
  close(): void;
  /** Refetches the stale queries in use that refetch on focus. */
  focus(): void;
  /**
   * The network is back: refetches the stale queries in use that refetch on reconnect, and sends
   * the queued changes. `online(false)`: it's gone, so changes that may queue wait.
   */
  online(online?: boolean): void;
  /** A change: `const save = cache.mutation(api.orders.update); await save.mutateAsync({ id, body })`. */
  mutation<A, R, C = unknown>(call: Mutable<A, R>, options?: MutationOptions<A, R, C>): Mutation<A, R, C>;
  /** The changes waiting for the network, oldest first, such as to show "2 changes not sent". */
  queued(): { route: RouteDef | undefined; args: unknown }[];
  /** The fetched data, to send with a server-rendered page. */
  dehydrate(): DehydratedCache;
  /** Takes in a server render's data, without replacing anything newer. */
  hydrate(state: DehydratedCache): void;
  /** Resolves once saved data is loaded: at once without `persist`, or when the client is created with `localStorage`. */
  readonly restored: Promise<void>;
  /** What's cached, for debugging. */
  entries(): { key: readonly unknown[]; state: QueryState<unknown> }[];
}

/**
 * Whether a change on `route` affects a GET route at `path` that reads `reads`: the change's path
 * up to its first parameter (`PUT /orders/{id}` → `/orders`) contains the path, or they share a tag.
 */
export function affects(route: RouteDef, path: string, reads: readonly string[]): boolean {
  if (route.changes?.some((tag) => reads.includes(tag))) return true;
  const base = route.path.split("/{")[0].replace(/\/+$/, "");
  return base === "" || path === base || path.startsWith(base + "/");
}

/** A TanStack Query client, as far as `tanstack()` uses it. */
export interface TanstackClient {
  invalidateQueries(filters: { predicate: (query: { meta?: Record<string, unknown> }) => boolean }): unknown;
  clear(): void;
}

/**
 * Keeps TanStack Query current, for teams that keep it: queries made with `call.options(args)`
 * are refreshed after the changes that affect them, and cleared on signing in and out.
 *
 * ```ts
 * const queryClient = new QueryClient();
 * const api = createClient({ baseUrl, cache: tanstack(queryClient) });
 * useQuery(api.orders.findOne.options({ id }));
 * ```
 */
export function tanstack(queryClient: TanstackClient): CacheLink {
  return {
    changed(route) {
      queryClient.invalidateQueries({
        predicate: (query) => {
          const meta = query.meta as { path?: unknown; reads?: unknown } | undefined;
          return typeof meta?.path === "string" && affects(route, meta.path, Array.isArray(meta.reads) ? meta.reads : []);
        },
      });
    },
    reset() {
      queryClient.clear();
    },
  };
}

interface CacheEntry {
  key: readonly unknown[];
  route: RouteDef;
  args: Record<string, unknown>;
  /** How to fetch it, with the ETag of the data it has; null for data from hydrate() that no query has used yet. */
  run: ((signal: AbortSignal, etag: string | null) => Promise<Fetched>) | null;
  state: QueryState<unknown>;
  /** The server's ETag for the data, or null when the data didn't come from the server as it is. */
  etag: string | null;
  invalid: boolean;
  inflight: Promise<unknown> | null;
  controller: AbortController | null;
  /** Each watcher with its options. */
  watchers: Map<() => void, QueryOptions<unknown>>;
  gc: ReturnType<typeof setTimeout> | null;
  intervals: Map<() => void, ReturnType<typeof setInterval>>;
}

/** A fetch's answer: the data, or `unchanged` when the server answered 304 to its ETag. */
interface Fetched {
  data: unknown;
  etag: string | null;
  unchanged: boolean;
}

/**
 * Fetches a call, sending the ETag of the data the cache has, so unchanged data comes back as a
 * 304 without a body (ADR 0043).
 */
async function fetchCall<A, R>(call: Queryable<A, R>, args: A, signal: AbortSignal, etag: string | null): Promise<Fetched> {
  const pending = call(args, { signal, headers: etag ? { "If-None-Match": etag } : undefined }) as Promise<R> & { result?: () => Promise<Result<R>> };
  if (typeof pending.result !== "function") return { data: await pending, etag: null, unchanged: false };
  const answer = await pending.result();
  if (!answer.ok) throw answer.error;
  return { data: answer.data, etag: answer.response?.headers.get("ETag") ?? null, unchanged: answer.status === 304 };
}

const PENDING: QueryState<unknown> = { data: undefined, error: undefined, status: "pending", fetching: false, stale: true, updatedAt: 0 };
const IDLE: MutationState<never> = { status: "idle", data: undefined, error: undefined };

/** A change waiting for the network, with the caller to tell if there is one. */
interface QueuedChange {
  route: RouteDef | undefined;
  args: unknown;
  send(): PromiseLike<unknown>;
  resolve?(data: unknown): void;
  reject?(error: unknown): void;
}

/** What `persist` keeps. */
interface SavedCache {
  v: 1;
  /** The fingerprint of the API, so data from another version isn't loaded. */
  api: string | null;
  at: number;
  queries: DehydratedQuery[];
  changes: { route: RouteDef; args: unknown }[];
}

/** A route as data: without its body check, a function. */
function plainRoute(route: RouteDef): RouteDef {
  const { validate: _, ...plain } = route;
  return plain;
}

/**
 * Storage in IndexedDB, for more data than localStorage holds:
 * `createCache({ persist: { storage: indexedDbStorage() } })`.
 */
export function indexedDbStorage(database = "marlin-cache"): PersistStorage {
  let opened: Promise<IDBDatabase> | null = null;
  const open = () => opened ??= new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open(database, 1);
    request.onupgradeneeded = () => request.result.createObjectStore("cache");
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  const run = <T>(mode: IDBTransactionMode, work: (store: IDBObjectStore) => IDBRequest<T>) =>
    open().then((db) => new Promise<T>((resolve, reject) => {
      const request = work(db.transaction("cache", mode).objectStore("cache"));
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error);
    }));
  return {
    getItem: (key) => run("readonly", (store) => store.get(key)).then((value) => (typeof value === "string" ? value : null)),
    setItem: (key, value) => run("readwrite", (store) => store.put(value, key)),
    removeItem: (key) => run("readwrite", (store) => store.delete(key)),
  };
}

/** Lets Node exit while the cache's timers wait, as in scripts and server-side rendering. */
function cacheUnref<T>(timer: T): T {
  (timer as { unref?: () => void }).unref?.();
  return timer;
}

/** Sorts object keys, so `{ a, b }` and `{ b, a }` are one key. */
function cacheStable(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(cacheStable);
  if (value === null || typeof value !== "object") return value;
  const out: Record<string, unknown> = {};
  for (const k of Object.keys(value).sort()) {
    const v = (value as Record<string, unknown>)[k];
    if (v !== undefined) out[k] = cacheStable(v);
  }
  return out;
}

/**
 * A query cache. Give it to the client, then query through it, or through the framework bindings
 * that `marlin ts-client --react` (or --vue, --svelte, --angular) writes:
 *
 * ```ts
 * const cache = createCache();
 * const api = createClient({ baseUrl, cache });
 * const order = cache.query(api.orders.findOne, { id });
 * order.subscribe(() => render(order.get()));
 * ```
 */
/** The server's stream of changes (ADR 0043), under the client's baseUrl. */
const LIVE_CHANGES: RouteDef = { method: "GET", path: "/_marlin/changes", params: {}, returns: "events" };

export function createCache(options: CacheOptions = {}): QueryCache {
  const entries = new Map<string, CacheEntry>();
  const staleTime = options.staleTime ?? 0;
  const gcTime = options.gcTime ?? 300_000;
  const persist = options.persist;
  const saveKey = persist?.key ?? "marlin-cache";
  let listening = false;
  let client: Client | null = null;
  let offline = (globalThis as { navigator?: { onLine?: boolean } }).navigator?.onLine === false;
  const queue: QueuedChange[] = [];
  let flushing = false;
  // Counts sign-ins: a change started before one never waits in the queue after it.
  let identity = 0;
  const signedOut = () => new Error("The signed-in user changed before this change was sent.");
  // Saving waits until the saved data is loaded, so it isn't overwritten first.
  let loaded = !persist;
  // Cleared before it was loaded, as by signing in: the saved data is dropped when it arrives.
  let discard = false;
  let saveTimer: ReturnType<typeof setTimeout> | null = null;
  let live: EventSubscription | null = null;
  let liveClosed = false;
  let liveWarned = false;
  let markRestored: () => void = () => {};
  const restored = new Promise<void>((resolve) => {
    markRestored = resolve;
  });
  if (!persist) markRestored();

  const hash = (key: readonly unknown[]) => JSON.stringify([options.scope?.() ?? null, ...key.map(cacheStable)]);

  const notify = (entry: CacheEntry) => {
    for (const listener of [...entry.watchers.keys()]) listener();
  };

  const setState = (entry: CacheEntry, change: Partial<QueryState<unknown>>) => {
    entry.state = { ...entry.state, ...change };
    if (change.updatedAt !== undefined || change.status === "pending") saveSoon();
    notify(entry);
  };

  const save = () => {
    if (!persist || !client || !loaded) return;
    const changes = queue.filter((c) => c.route && c.route.body !== "multipart")
      .map((c) => ({ route: plainRoute(c.route!), args: c.args }));
    const queries = cache.dehydrate().queries;
    try {
      const saved: SavedCache = { v: 1, api: client.fingerprint ?? null, at: Date.now(), queries, changes };
      const done = queries.length === 0 && changes.length === 0
        ? persist.storage.removeItem(saveKey)
        : persist.storage.setItem(saveKey, JSON.stringify(saved));
      Promise.resolve(done).catch(() => {});
    } catch {
      // Full storage, or data that isn't JSON: the cache works on without saving.
    }
  };

  // At most one write a second.
  const saveSoon = () => {
    if (!persist || saveTimer) return;
    saveTimer = cacheUnref(setTimeout(() => {
      saveTimer = null;
      save();
    }, 1000));
  };

  const loadSaved = (text: string | null | undefined) => {
    try {
      const saved = text ? JSON.parse(text) as SavedCache : null;
      if (saved && !discard && saved.v === 1 && saved.api === (client?.fingerprint ?? null) && Date.now() - saved.at <= (persist?.maxAge ?? 86_400_000)) {
        cache.hydrate(saved);
        queue.unshift(...saved.changes.map((c): QueuedChange => ({
          route: c.route, args: c.args, send: () => client!.call(c.route, c.args as Record<string, unknown>),
        })));
      } else if (saved) {
        Promise.resolve(persist?.storage.removeItem(saveKey)).catch(() => {});
      }
    } catch {
      // Saved data that can't be read is dropped at the next save.
    }
    loaded = true;
    markRestored();
    flush();
  };

  const isStale = (entry: CacheEntry, fresh = staleTime) =>
    entry.invalid || entry.state.status !== "success" || Date.now() - entry.state.updatedAt >= fresh;

  const entryOf = (key: readonly unknown[], route: RouteDef, args: Record<string, unknown>,
                   run: (signal: AbortSignal, etag: string | null) => Promise<Fetched>, initial?: unknown): CacheEntry => {
    const id = hash(key);
    let entry = entries.get(id);
    if (!entry) {
      entry = {
        key, route, args, run, invalid: false, inflight: null, controller: null, watchers: new Map(), gc: null, intervals: new Map(), etag: null,
        state: initial === undefined ? PENDING : { ...PENDING, data: initial, status: "success" },
      };
      entries.set(id, entry);
      scheduleGc(id, entry);
    } else if (!entry.run) {
      // Hydrated data, now used by a query.
      entry.run = run;
      entry.args = args;
    }
    return entry;
  };

  const scheduleGc = (id: string, entry: CacheEntry) => {
    if (entry.gc) clearTimeout(entry.gc);
    entry.gc = cacheUnref(setTimeout(() => {
      if (entry.watchers.size === 0 && entries.get(id) === entry) {
        entries.delete(id);
        saveSoon();
      }
    }, gcTime));
  };

  const load = (entry: CacheEntry): Promise<unknown> => {
    if (entry.inflight) return entry.inflight;
    if (!entry.run) return Promise.resolve(entry.state.data);
    const controller = new AbortController();
    entry.controller = controller;
    setState(entry, { fetching: true });
    const run = entry.run(controller.signal, entry.state.status === "success" ? entry.etag : null).then(
      (fetched) => {
        if (entry.controller !== controller) return entry.state.data;
        entry.invalid = false;
        if (fetched.unchanged) {
          setState(entry, { error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
          return entry.state.data;
        }
        entry.etag = fetched.etag;
        setState(entry, { data: fetched.data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
        return fetched.data;
      },
      (error) => {
        if (entry.controller !== controller) return entry.state.data;
        setState(entry, { error, status: "error", fetching: false });
        throw error;
      },
    ).finally(() => {
      if (entry.inflight === run) entry.inflight = null;
    });
    entry.inflight = run;
    // A query's failure is in its state; only fetch() callers see it thrown.
    run.catch(() => {});
    return run;
  };

  const markStale = (entry: CacheEntry) => {
    entry.invalid = true;
    if (!entry.state.stale) setState(entry, { stale: true });
    const used = [...entry.watchers.values()].some((o) => o.enabled !== false);
    if (used) load(entry);
  };

  const refetchWhere = (wanted: (o: QueryOptions<unknown>) => boolean) => {
    for (const entry of entries.values()) {
      const watching = [...entry.watchers.values()].filter((o) => o.enabled !== false);
      if (watching.some(wanted) && isStale(entry, Math.min(...watching.map((o) => o.staleTime ?? staleTime)))) load(entry);
    }
  };

  // A change someone made: the queries that read its tags, or sit under its path, refetch.
  const liveChange = (path: string | null, tags: readonly string[]) => {
    for (const entry of entries.values()) {
      const reads = entry.route.reads ?? [];
      const under = path !== null && (path === "" || entry.route.path === path || entry.route.path.startsWith(path + "/"));
      if (!under && !tags.some((tag) => reads.includes(tag))) continue;
      // A fetch that started before the change may answer with the data from before it.
      entry.controller?.abort();
      entry.controller = null;
      entry.inflight = null;
      markStale(entry);
    }
  };

  const openLive = () => {
    if (!options.live || !client || live || liveClosed) return;
    let opened = false;
    live = client.events(LIVE_CHANGES, undefined, {
      onOpen: () => {
        // Changes made while the stream was down weren't heard.
        if (opened) cache.invalidate();
        opened = true;
      },
      onEvent: (event) => {
        if (event.name !== "changes") return;
        const change = (event.data ?? {}) as { path?: unknown; tags?: unknown };
        const tags = Array.isArray(change.tags) ? change.tags.filter((t): t is string => typeof t === "string") : [];
        liveChange(typeof change.path === "string" ? change.path : null, tags);
      },
      onError: (error, retrying) => {
        if (retrying || liveWarned) return;
        liveWarned = true;
        console.warn(error.status === 404
          ? "Live changes are off on the server: set marlin.client.changes.enabled: true, or remove live from createCache()."
          : `Live changes stopped (${error.status}): ${error.message}. Queries refresh on focus and after this tab's changes.`);
      },
    });
  };

  const listen = () => {
    if (listening || options.listen === false) return;
    const target = globalThis as { addEventListener?: (type: string, listener: () => void) => void; document?: { visibilityState?: string } };
    if (typeof target.addEventListener !== "function") return;
    listening = true;
    target.addEventListener("visibilitychange", () => {
      if (target.document?.visibilityState !== "hidden") cache.focus();
    });
    target.addEventListener("focus", () => cache.focus());
    target.addEventListener("online", () => cache.online());
    target.addEventListener("offline", () => cache.online(false));
  };

  /** Sends the queued changes in order, until one can't reach the server. */
  const flush = async () => {
    if (flushing || offline || !loaded) return;
    flushing = true;
    try {
      while (queue.length > 0 && !offline) {
        const change = queue[0];
        try {
          const data = await change.send();
          queue.shift();
          change.resolve?.(data);
        } catch (error) {
          // Unreachable because the network went: it waits for the next time it's back. Any other
          // failure fails it, as it would have without the queue.
          if ((error as { status?: unknown } | null)?.status === 0 && offline) break;
          queue.shift();
          change.reject?.(error);
        }
        saveSoon();
      }
    } finally {
      flushing = false;
    }
  };

  /** Runs a change, or queues it while offline when it may wait. */
  const send = <A, R>(call: Mutable<A, R>, args: A, queueing: boolean, startedAs: number, paused: () => void): Promise<R> => {
    if (!queueing || (!offline && queue.length === 0)) return call(args);
    if (startedAs !== identity) return Promise.reject(signedOut());
    return new Promise<R>((resolve, reject) => {
      queue.push({ route: call.route, args, send: () => call(args), resolve: resolve as (data: unknown) => void, reject });
      if (offline) paused();
      saveSoon();
      flush();
    });
  };

  const watch = <T>(entry: CacheEntry, options: QueryOptions<T>, placeholder: () => T | undefined): Query<T> => {
    let opts = options as QueryOptions<unknown>;
    let lastState: QueryState<unknown> | null = null;
    let lastView: QueryState<T> | null = null;
    let listener: (() => void) | null = null;
    const startInterval = () => {
      if (!listener) return;
      const old = entry.intervals.get(listener);
      if (old) clearInterval(old);
      entry.intervals.delete(listener);
      if (opts.refetchInterval && opts.enabled !== false) {
        entry.intervals.set(listener, cacheUnref(setInterval(() => load(entry), opts.refetchInterval)));
      }
    };
    const query: Query<T> = {
      get: () => {
        if (entry.state === lastState && lastView) return lastView;
        lastState = entry.state;
        const shown = entry.state.data === undefined ? placeholder() : undefined;
        lastView = (shown === undefined ? entry.state : { ...entry.state, data: shown }) as QueryState<T>;
        return lastView;
      },
      subscribe: (onChange) => {
        listener = onChange;
        entry.watchers.set(onChange, opts);
        if (entry.gc) clearTimeout(entry.gc);
        listen();
        if (opts.enabled !== false && isStale(entry, opts.staleTime ?? staleTime)) load(entry);
        startInterval();
        return () => {
          const interval = entry.intervals.get(onChange);
          if (interval) clearInterval(interval);
          entry.intervals.delete(onChange);
          entry.watchers.delete(onChange);
          if (listener === onChange) listener = null;
          if (entry.watchers.size === 0) scheduleGc(hash(entry.key), entry);
        };
      },
      refetch: () => load(entry).then((d) => d as T, () => undefined),
      setOptions: (next) => {
        const wasEnabled = opts.enabled !== false;
        opts = next as QueryOptions<unknown>;
        if (!listener) return;
        entry.watchers.set(listener, opts);
        startInterval();
        if (!wasEnabled && opts.enabled !== false && isStale(entry, opts.staleTime ?? staleTime)) load(entry);
      },
    };
    return query;
  };

  const callEntry = <A, R>(call: Queryable<A, R>, args: A, initial?: R) =>
    entryOf(call.key(args), call.route, (args ?? {}) as Record<string, unknown>, (signal, etag) => fetchCall(call, args, signal, etag), initial);

  /** A PUT or PATCH of one record (a path with a parameter) and the GET of that same record. */
  const sameTarget = (entry: CacheEntry, route: RouteDef, args: Record<string, unknown>) =>
    (route.method === "PUT" || route.method === "PATCH") && route.path.includes("{")
    && entry.route.method === "GET" && entry.route.path === route.path
    && Object.entries(route.params).every(([name, where]) => where !== "path" || String(entry.args[name]) === String(args[name]));

  const cache: QueryCache = {
    query: (call, args, options = {}) =>
      watch(callEntry(call, args, options.initialData), options, () => options.placeholderData),

    infinite: <A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">,
                                                        options: QueryOptions<Slice<T>[]> = {}) => {
      const page = (cursor: string | null | undefined, signal?: AbortSignal) =>
        call({ ...args, cursor: cursor ?? undefined } as A, { signal });
      let entry: CacheEntry;
      // A refresh fetches as many pages as were shown, following the new cursors.
      const run = async (signal: AbortSignal): Promise<Fetched> => {
        const shown = Math.max(1, (entry.state.data as Slice<T>[] | undefined)?.length ?? 1);
        const pages: Slice<T>[] = [];
        let cursor: string | null | undefined = undefined;
        do {
          const next: Slice<T> = await page(cursor, signal);
          pages.push(next);
          cursor = next.next;
        } while (cursor && pages.length < shown);
        return { data: pages, etag: null, unchanged: false };
      };
      entry = entryOf(["infinite", ...call.key(args as A)], call.route, args as Record<string, unknown>, run, options.initialData);
      const base = watch(entry, options, () => options.placeholderData);
      let lastPages: QueryState<Slice<T>[]> | null = null;
      let lastView: InfiniteState<T> | null = null;
      const infinite: InfiniteQuery<T> = {
        ...base,
        get: () => {
          const state = base.get();
          if (state === lastPages && lastView) return lastView;
          lastPages = state;
          const pages = state.data ?? [];
          lastView = { ...state, items: pages.flatMap((p) => p.items), hasNext: pages.length > 0 && !!pages[pages.length - 1].next };
          return lastView;
        },
        fetchNext: async () => {
          const pages = (entry.state.data as Slice<T>[] | undefined) ?? [];
          const cursor = pages.length > 0 ? pages[pages.length - 1].next : undefined;
          if (pages.length > 0 && !cursor) return;
          if (entry.inflight) await entry.inflight.catch(() => {});
          setState(entry, { fetching: true });
          try {
            const next = await page(cursor);
            setState(entry, { data: [...pages, next], error: undefined, status: "success", fetching: false, updatedAt: Date.now() });
          } catch (error) {
            setState(entry, { error, status: "error", fetching: false });
          }
        },
      };
      return infinite;
    },

    fetch: async (call, args, options = {}) => {
      const entry = callEntry(call, args);
      if (!isStale(entry, options.staleTime ?? staleTime)) return entry.state.data as never;
      return (await load(entry)) as never;
    },

    prefetch: async (call, args, options) => {
      await cache.fetch(call, args, options).catch(() => {});
    },

    get: (call, args) => entries.get(hash(call.key(args)))?.state.data as never,

    set: (call, args, data) => {
      const entry = callEntry(call, args);
      const before = entry.state.data as never;
      const next = typeof data === "function" ? (data as (c: unknown) => unknown)(before) : data;
      // A fetch already running would overwrite it with older data.
      entry.controller?.abort();
      entry.controller = null;
      entry.inflight = null;
      // Not the server's data any more, so a 304 mustn't keep it.
      entry.etag = null;
      setState(entry, { data: next, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
      entry.invalid = false;
      return before;
    },

    invalidate: (target) => {
      for (const entry of entries.values()) {
        const hit = target === undefined
          || (typeof target === "function" && entry.route === target.route)
          || (typeof target === "string" && (target.startsWith("/")
            ? entry.route.path === target || entry.route.path.startsWith(target.replace(/\/+$/, "") + "/")
            : entry.route.reads?.includes(target) === true));
        if (hit) markStale(entry);
      }
    },

    clear: () => {
      for (const entry of entries.values()) {
        entry.controller?.abort();
        entry.controller = null;
        entry.inflight = null;
        entry.invalid = false;
        entry.etag = null;
        setState(entry, PENDING);
        if ([...entry.watchers.values()].some((o) => o.enabled !== false)) load(entry);
      }
      for (const [id, entry] of entries) {
        if (entry.watchers.size === 0) entries.delete(id);
      }
      // At once, so another user never finds the last one's data after a reload.
      if (!loaded) discard = true;
      if (saveTimer) clearTimeout(saveTimer);
      saveTimer = null;
      save();
    },

    focus: () => refetchWhere((o) => o.refetchOnFocus !== false),
    online: (online = true) => {
      offline = !online;
      if (!online) return;
      refetchWhere((o) => o.refetchOnReconnect !== false);
      flush();
    },

    mutation: <A, R, C = unknown>(call: Mutable<A, R>, initial: MutationOptions<A, R, C> = {}): Mutation<A, R, C> => {
      let opts = initial;
      let state: MutationState<R> = IDLE;
      let run = 0;
      const listeners = new Set<() => void>();
      listen();
      // Only the latest run shows in the state.
      const show = (id: number, next: MutationState<R>) => {
        if (id !== run) return;
        state = next;
        for (const listener of [...listeners]) listener();
      };
      const mutateAsync = async (args: A): Promise<R> => {
        const id = ++run;
        const o = opts;
        const startedAs = identity;
        show(id, { status: "pending", data: undefined, error: undefined });
        let context: C | undefined;
        try {
          context = await o.onMutate?.(args);
          const data = await send(call, args, (o.offline ?? options.offline) === "queue", startedAs,
            () => show(id, { status: "paused", data: undefined, error: undefined }));
          show(id, { status: "success", data, error: undefined });
          await o.onSuccess?.(data, args, context);
          await o.onSettled?.(data, undefined, args, context);
          return data;
        } catch (error) {
          show(id, { status: "error", data: undefined, error });
          await o.onError?.(error, args, context);
          await o.onSettled?.(undefined, error, args, context);
          throw error;
        }
      };
      return {
        get: () => state,
        subscribe: (listener) => {
          listeners.add(listener);
          return () => {
            listeners.delete(listener);
          };
        },
        mutate: (args) => {
          mutateAsync(args).catch(() => {});
        },
        mutateAsync,
        reset: () => {
          run++;
          state = IDLE;
          for (const listener of [...listeners]) listener();
        },
        setOptions: (next) => {
          opts = next;
        },
      };
    },

    queued: () => queue.map((c) => ({ route: c.route, args: c.args })),

    dehydrate: () => ({
      queries: [...entries].filter(([, e]) => e.state.status === "success" && e.state.data !== undefined
        && (e.route.returns === "json" || e.route.returns === "optional" || e.route.returns === "text"))
        .map(([id, e]) => ({ id, key: e.key, route: plainRoute(e.route), args: e.args, data: e.state.data, updatedAt: e.state.updatedAt,
          etag: e.etag })),
    }),

    hydrate: (state) => {
      for (const q of state?.queries ?? []) {
        const entry = entries.get(q.id);
        const data = { data: q.data, error: undefined, status: "success" as const, stale: Date.now() - q.updatedAt >= staleTime, updatedAt: q.updatedAt };
        if (!entry) {
          const created: CacheEntry = {
            key: q.key, route: q.route, args: q.args, run: null, invalid: false, inflight: null, controller: null,
            watchers: new Map(), gc: null, intervals: new Map(), state: { ...PENDING, ...data }, etag: q.etag ?? null,
          };
          entries.set(q.id, created);
          scheduleGc(q.id, created);
        } else if (entry.state.updatedAt < q.updatedAt) {
          entry.etag = q.etag ?? null;
          setState(entry, data);
        }
      }
    },

    restored,

    entries: () => [...entries.values()].map((e) => ({ key: e.key, state: e.state })),

    changed: (route, args, data) => {
      for (const entry of entries.values()) {
        // A PUT or PATCH that answers with the record it changed updates that record's query directly.
        if (data !== undefined && data !== null && typeof data === "object" && sameTarget(entry, route, args)
            && entry.key[0] !== "infinite") {
          entry.controller?.abort();
          entry.controller = null;
          entry.inflight = null;
          entry.invalid = false;
          entry.etag = null;
          setState(entry, { data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
        } else if (affects(route, entry.route.path, entry.route.reads ?? [])) {
          markStale(entry);
        }
      }
    },

    reset: () => {
      // Changes waiting to be sent were the last user's.
      identity++;
      for (const change of queue.splice(0)) change.reject?.(signedOut());
      cache.clear();
      // The stream heard what the last user could see: listen again as the new one.
      live?.close();
      live = null;
      openLive();
    },

    close: () => {
      liveClosed = true;
      live?.close();
      live = null;
    },

    attach: (attached) => {
      if (client) return;
      client = attached;
      listen();
      openLive();
      if (!persist) {
        flush();
        return;
      }
      let text: ReturnType<PersistStorage["getItem"]>;
      try {
        text = persist.storage.getItem(saveKey);
      } catch {
        text = null;
      }
      // localStorage answers at once, so the first render has the data; AsyncStorage and IndexedDB later.
      if (text && typeof (text as Promise<unknown>).then === "function") {
        (text as Promise<string | null | undefined>).then(loadSaved, () => loadSaved(null));
      } else {
        loadSaved(text as string | null | undefined);
      }
    },
  };
  return cache;
}
