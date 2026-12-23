import type { Slice } from "./runtime";
import type { InfiniteState, Mutable, MutationOptions, MutationState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";
/** Svelte's store contract: `$store` in a component reads it. */
export interface Readable<T> {
    subscribe(run: (value: T) => void): () => void;
}
export interface QueryStore<T> extends Readable<QueryState<T>> {
    refetch(): Promise<unknown>;
}
export interface InfiniteStore<T> extends Readable<InfiniteState<T>> {
    fetchNext(): Promise<void>;
    refetch(): Promise<unknown>;
}
export interface MutationStore<A, R> extends Readable<MutationState<R>> {
    /** Runs the change. Errors go to `$store.error` and `onError`, not to the caller. */
    mutate(args: A): void;
    /** Runs the change and resolves to its answer, or rejects with its error. */
    mutateAsync(args: A): Promise<R>;
    reset(): void;
}
interface Stores {
    /**
     * The data of a call, kept current: `const order = query(api.orders.findOne, { id })`, then
     * `$order.data`. For arguments that change, make it again: `$: order = query(api.orders.findOne, { id })`,
     * or `const order = $derived(query(api.orders.findOne, { id }))` with runes.
     */
    query<A, R>(call: Queryable<A, R>, args: A, options?: QueryOptions<R>): QueryStore<R>;
    /** The pages of a paged call: `$orders.items`, `$orders.hasNext` and `orders.fetchNext()`. */
    infinite<A extends {
        cursor?: string | null;
    }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">, options?: QueryOptions<Slice<T>[]>): InfiniteStore<T>;
    /** A change: `const save = mutation(api.orders.update)`, then `save.mutate({ id, body })` and `$save.status`. */
    mutation<A, R, C = unknown>(call: Mutable<A, R>, options?: MutationOptions<A, R, C>): MutationStore<A, R>;
}
/**
 * The stores, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { query, infinite, mutation } = createStores(cache);
 * ```
 */
export declare function createStores(cache: QueryCache): Stores;
export {};
