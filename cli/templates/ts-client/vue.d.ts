import * as vue from "vue";
import type { Slice } from "./runtime";
import type { InfiniteState, Mutable, MutationOptions, MutationState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";
/** A query's state as refs, with `refetch`. */
export interface QueryRefs<T> {
    data: vue.Ref<T | undefined>;
    error: vue.Ref<unknown>;
    status: vue.Ref<QueryState<T>["status"]>;
    fetching: vue.Ref<boolean>;
    stale: vue.Ref<boolean>;
    updatedAt: vue.Ref<number>;
    /** The whole state, as one ref. */
    state: vue.Ref<QueryState<T>>;
    refetch(): Promise<unknown>;
}
export interface InfiniteRefs<T> extends Omit<QueryRefs<Slice<T>[]>, "state"> {
    items: vue.Ref<T[]>;
    hasNext: vue.Ref<boolean>;
    state: vue.Ref<InfiniteState<T>>;
    fetchNext(): Promise<void>;
}
export interface MutationRefs<A, R> {
    status: vue.Ref<MutationState<R>["status"]>;
    data: vue.Ref<R | undefined>;
    error: vue.Ref<unknown>;
    /** Runs the change. Errors go to `error` and `onError`, not to the caller. */
    mutate(args: A): void;
    /** Runs the change and resolves to its answer, or rejects with its error. */
    mutateAsync(args: A): Promise<R>;
    reset(): void;
}
interface Composables {
    /**
     * The data of a call, kept current: `const { data, status } = useQuery(api.orders.findOne, () => ({ id: props.id }))`.
     * Arguments and options may be refs or getters; the query follows them.
     */
    useQuery<A, R, S = R>(call: Queryable<A, R>, args: vue.MaybeRefOrGetter<A>, options?: vue.MaybeRefOrGetter<QueryOptions<R> & {
        select?: (data: R) => S;
    }>): QueryRefs<S>;
    /** The pages of a paged call: `items`, `hasNext` and `fetchNext()`. */
    useInfiniteQuery<A extends {
        cursor?: string | null;
    }, T>(call: Queryable<A, Slice<T>>, args: vue.MaybeRefOrGetter<Omit<A, "cursor">>, options?: vue.MaybeRefOrGetter<QueryOptions<Slice<T>[]>>): InfiniteRefs<T>;
    /** A change: `const save = useMutation(api.orders.update); save.mutate({ id, body })`. */
    useMutation<A, R, C = unknown>(call: Mutable<A, R>, options?: MutationOptions<A, R, C>): MutationRefs<A, R>;
}
/**
 * The composables, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { useQuery, useInfiniteQuery, useMutation } = createComposables(cache);
 * ```
 *
 * Call them in `setup()` or another effect scope; they stop watching when it ends.
 */
export declare function createComposables(cache: QueryCache): Composables;
export {};
