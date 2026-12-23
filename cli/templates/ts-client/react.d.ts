import type { Slice } from "./runtime";
import type { InfiniteState, Mutable, MutationOptions, MutationState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";
/** A query's state as a hook returns it, with `refetch`. */
export type QueryResult<T> = QueryState<T> & {
    refetch(): Promise<unknown>;
};
export interface SuspenseResult<T> extends QueryResult<T> {
    data: T;
}
export type InfiniteResult<T> = InfiniteState<T> & {
    fetchNext(): Promise<void>;
    refetch(): Promise<unknown>;
};
export interface MutationResult<A, R> extends MutationState<R> {
    /** Runs the change. Errors go to `error` and `onError`, not to the caller. */
    mutate(args: A): void;
    /** Runs the change and resolves to its answer, or rejects with its error. */
    mutateAsync(args: A): Promise<R>;
    reset(): void;
}
interface Hooks {
    /**
     * The data of a call, from the cache and kept current: `const { data, status } = useQuery(api.orders.findOne, { id })`.
     * `select` picks from the data, such as one field.
     */
    useQuery<A, R, S = R>(call: Queryable<A, R>, args: A, options?: QueryOptions<R> & {
        select?: (data: R) => S;
    }): QueryResult<S>;
    /** Like useQuery, but suspends until there's data, for a `<Suspense>` boundary, and throws errors to the error boundary. */
    useSuspenseQuery<A, R>(call: Queryable<A, R>, args: A, options?: Omit<QueryOptions<R>, "enabled" | "placeholderData">): SuspenseResult<R>;
    /** The pages of a paged call: `items`, `hasNext` and `fetchNext()`. */
    useInfiniteQuery<A extends {
        cursor?: string | null;
    }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">, options?: QueryOptions<Slice<T>[]>): InfiniteResult<T>;
    /**
     * A change: `const save = useMutation(api.orders.update); save.mutate({ id, body })`. When it
     * succeeds, the client refreshes the queries it affects.
     */
    useMutation<A, R, C = unknown>(call: Mutable<A, R>, options?: MutationOptions<A, R, C>): MutationResult<A, R>;
}
/**
 * The hooks, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation } = createHooks(cache);
 * ```
 */
export declare function createHooks(cache: QueryCache): Hooks;
export {};
