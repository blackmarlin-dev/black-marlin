import type { CallOptions, Slice } from "./runtime";
import type { InfiniteState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";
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
export interface MutationOptions<A, R, C> {
    /** Runs before the call, such as an optimistic `cache.set`; what it returns is the context. */
    onMutate?(args: A): C | Promise<C>;
    onSuccess?(data: R, args: A, context: C | undefined): void | Promise<void>;
    /** Runs when the call fails, such as to put back what `onMutate` replaced. */
    onError?(error: unknown, args: A, context: C | undefined): void | Promise<void>;
    onSettled?(data: R | undefined, error: unknown, args: A, context: C | undefined): void | Promise<void>;
}
export interface MutationResult<A, R> {
    status: "idle" | "pending" | "success" | "error";
    data: R | undefined;
    error: unknown;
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
    useMutation<A, R, C = unknown>(call: (args: A, options?: CallOptions) => Promise<R>, options?: MutationOptions<A, R, C>): MutationResult<A, R>;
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
