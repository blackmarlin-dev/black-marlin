// The query cache of a client written by `marlin ts-client` (ADR 0043): queries kept and shared,
// refreshed when they go stale, and refreshed after the changes that affect them, by path and by
// the routes' @Reads and @Changes tags. It's the same in every generated client; don't edit it.
// Nothing here is bundled unless the app imports createCache or tanstack.
import type { CacheLink, CallOptions, RouteDef, Slice } from "./runtime";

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
  /** Forgets everything, as signing out does; queries in use fetch again. */
  clear(): void;
  /** Refetches the stale queries in use that refetch on focus. */
  focus(): void;
  /** Refetches the stale queries in use that refetch on reconnect. */
  online(): void;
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
  run: (signal: AbortSignal) => Promise<unknown>;
  state: QueryState<unknown>;
  invalid: boolean;
  inflight: Promise<unknown> | null;
  controller: AbortController | null;
  /** Each watcher with its options. */
  watchers: Map<() => void, QueryOptions<unknown>>;
  gc: ReturnType<typeof setTimeout> | null;
  intervals: Map<() => void, ReturnType<typeof setInterval>>;
}

const PENDING: QueryState<unknown> = { data: undefined, error: undefined, status: "pending", fetching: false, stale: true, updatedAt: 0 };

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
 * A query cache. Give it to the client, then query through it, or through the React hooks that
 * `marlin ts-client --react` writes:
 *
 * ```ts
 * const cache = createCache();
 * const api = createClient({ baseUrl, cache });
 * const order = cache.query(api.orders.findOne, { id });
 * order.subscribe(() => render(order.get()));
 * ```
 */
export function createCache(options: CacheOptions = {}): QueryCache {
  const entries = new Map<string, CacheEntry>();
  const staleTime = options.staleTime ?? 0;
  const gcTime = options.gcTime ?? 300_000;
  let listening = false;

  const hash = (key: readonly unknown[]) => JSON.stringify([options.scope?.() ?? null, ...key.map(cacheStable)]);

  const notify = (entry: CacheEntry) => {
    for (const listener of [...entry.watchers.keys()]) listener();
  };

  const setState = (entry: CacheEntry, change: Partial<QueryState<unknown>>) => {
    entry.state = { ...entry.state, ...change };
    notify(entry);
  };

  const isStale = (entry: CacheEntry, fresh = staleTime) =>
    entry.invalid || entry.state.status !== "success" || Date.now() - entry.state.updatedAt >= fresh;

  const entryOf = (key: readonly unknown[], route: RouteDef, args: Record<string, unknown>,
                   run: (signal: AbortSignal) => Promise<unknown>, initial?: unknown): CacheEntry => {
    const id = hash(key);
    let entry = entries.get(id);
    if (!entry) {
      entry = {
        key, route, args, run, invalid: false, inflight: null, controller: null, watchers: new Map(), gc: null, intervals: new Map(),
        state: initial === undefined ? PENDING : { ...PENDING, data: initial, status: "success" },
      };
      entries.set(id, entry);
      scheduleGc(id, entry);
    }
    return entry;
  };

  const scheduleGc = (id: string, entry: CacheEntry) => {
    if (entry.gc) clearTimeout(entry.gc);
    entry.gc = cacheUnref(setTimeout(() => {
      if (entry.watchers.size === 0 && entries.get(id) === entry) entries.delete(id);
    }, gcTime));
  };

  const load = (entry: CacheEntry): Promise<unknown> => {
    if (entry.inflight) return entry.inflight;
    const controller = new AbortController();
    entry.controller = controller;
    setState(entry, { fetching: true });
    const run = entry.run(controller.signal).then(
      (data) => {
        if (entry.controller !== controller) return entry.state.data;
        entry.invalid = false;
        setState(entry, { data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
        return data;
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
    entryOf(call.key(args), call.route, (args ?? {}) as Record<string, unknown>, (signal) => call(args, { signal }), initial);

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
      const run = async (signal: AbortSignal) => {
        const shown = Math.max(1, (entry.state.data as Slice<T>[] | undefined)?.length ?? 1);
        const pages: Slice<T>[] = [];
        let cursor: string | null | undefined = undefined;
        do {
          const next: Slice<T> = await page(cursor, signal);
          pages.push(next);
          cursor = next.next;
        } while (cursor && pages.length < shown);
        return pages;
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
        setState(entry, PENDING);
        if ([...entry.watchers.values()].some((o) => o.enabled !== false)) load(entry);
      }
      for (const [id, entry] of entries) {
        if (entry.watchers.size === 0) entries.delete(id);
      }
    },

    focus: () => refetchWhere((o) => o.refetchOnFocus !== false),
    online: () => refetchWhere((o) => o.refetchOnReconnect !== false),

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
          setState(entry, { data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
        } else if (affects(route, entry.route.path, entry.route.reads ?? [])) {
          markStale(entry);
        }
      }
    },

    reset: () => cache.clear(),
  };
  return cache;
}
