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
    /** Forgets everything, as signing out does; queries in use fetch again. */
    clear(): void;
    /** Refetches the stale queries in use that refetch on focus. */
    focus(): void;
    /** Refetches the stale queries in use that refetch on reconnect. */
    online(): void;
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
export declare function createCache(options?: CacheOptions): QueryCache;
