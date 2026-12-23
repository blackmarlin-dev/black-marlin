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
/** A change the cache can run: any generated call, or a function that calls several. */
export type Mutable<A, R> = ((args: A, options?: CallOptions) => Promise<R>) & {
    readonly route?: RouteDef;
};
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
    infinite<A extends {
        cursor?: string | null;
    }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">, options?: QueryOptions<Slice<T>[]>): InfiniteQuery<T>;
    /** The data, fresh from the cache or fetched (shared with a fetch already running). */
    fetch<A, R>(call: Queryable<A, R>, args: A, options?: {
        staleTime?: number;
    }): Promise<R>;
    /** Fetches into the cache ahead of time, such as on hover; fresh data isn't fetched again. */
    prefetch<A, R>(call: Queryable<A, R>, args: A, options?: {
        staleTime?: number;
    }): Promise<void>;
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
    queued(): {
        route: RouteDef | undefined;
        args: unknown;
    }[];
    /** The fetched data, to send with a server-rendered page. */
    dehydrate(): DehydratedCache;
    /** Takes in a server render's data, without replacing anything newer. */
    hydrate(state: DehydratedCache): void;
    /** Resolves once saved data is loaded: at once without `persist`, or when the client is created with `localStorage`. */
    readonly restored: Promise<void>;
    /** What's cached, for debugging. */
    entries(): {
        key: readonly unknown[];
        state: QueryState<unknown>;
    }[];
}
/**
 * Whether a change on `route` affects a GET route at `path` that reads `reads`: the change's path
 * up to its first parameter (`PUT /orders/{id}` → `/orders`) contains the path, or they share a tag.
 */
export declare function affects(route: RouteDef, path: string, reads: readonly string[]): boolean;
/** A TanStack Query client, as far as `tanstack()` uses it. */
export interface TanstackClient {
    invalidateQueries(filters: {
        predicate: (query: {
            meta?: Record<string, unknown>;
        }) => boolean;
    }): unknown;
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
export declare function tanstack(queryClient: TanstackClient): CacheLink;
/**
 * Storage in IndexedDB, for more data than localStorage holds:
 * `createCache({ persist: { storage: indexedDbStorage() } })`.
 */
export declare function indexedDbStorage(database?: string): PersistStorage;
export declare function createCache(options?: CacheOptions): QueryCache;
