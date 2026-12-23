// Vue composables over the query cache of a client written by `marlin ts-client --vue` (ADR 0043).
// It's the same in every generated client; don't edit it.
import * as vue from "vue";
import type { Slice } from "./runtime";
import type { InfiniteQuery, InfiniteState, Mutable, Mutation, MutationOptions, MutationState, Query, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";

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
  useQuery<A, R, S = R>(call: Queryable<A, R>, args: vue.MaybeRefOrGetter<A>,
                        options?: vue.MaybeRefOrGetter<QueryOptions<R> & { select?: (data: R) => S }>): QueryRefs<S>;
  /** The pages of a paged call: `items`, `hasNext` and `fetchNext()`. */
  useInfiniteQuery<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: vue.MaybeRefOrGetter<Omit<A, "cursor">>,
                                                            options?: vue.MaybeRefOrGetter<QueryOptions<Slice<T>[]>>): InfiniteRefs<T>;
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
export function createComposables(cache: QueryCache): Composables {
  /** Follows a query that's made again whenever the arguments' key changes. */
  function follow<A, Q extends Query<unknown>>(call: Queryable<never, unknown>, args: vue.MaybeRefOrGetter<A>,
                                               options: vue.MaybeRefOrGetter<QueryOptions<never>> | undefined,
                                               make: (args: A, options: QueryOptions<never>) => Q) {
    let query: Q | null = null;
    let stop: (() => void) | null = null;
    const state = vue.shallowRef<ReturnType<Q["get"]>>();
    vue.watch(() => JSON.stringify(call.key(vue.toValue(args) as never)), () => {
      stop?.();
      const q = make(vue.toValue(args), vue.toValue(options) ?? {});
      query = q;
      state.value = q.get() as ReturnType<Q["get"]>;
      stop = q.subscribe(() => {
        state.value = q.get() as ReturnType<Q["get"]>;
      });
    }, { immediate: true });
    vue.watch(() => vue.toValue(options), (next) => query?.setOptions(next ?? {}));
    vue.onScopeDispose(() => stop?.());
    return { state: state as vue.Ref<ReturnType<Q["get"]>>, current: () => query! };
  }

  function useQuery<A, R, S = R>(call: Queryable<A, R>, args: vue.MaybeRefOrGetter<A>,
                                 options?: vue.MaybeRefOrGetter<QueryOptions<R> & { select?: (data: R) => S }>): QueryRefs<S> {
    const { state, current } = follow(call as Queryable<never, unknown>, args, options as vue.MaybeRefOrGetter<QueryOptions<never>>,
      (a, o) => cache.query(call, a, o as QueryOptions<R>));
    const data = vue.computed(() => {
      const value = state.value.data as R | undefined;
      const select = vue.toValue(options)?.select;
      return (value === undefined || !select ? value : select(value)) as S | undefined;
    });
    const view = vue.computed(() => ({ ...state.value, data: data.value }) as QueryState<S>);
    return {
      data,
      error: vue.computed(() => state.value.error),
      status: vue.computed(() => state.value.status),
      fetching: vue.computed(() => state.value.fetching),
      stale: vue.computed(() => state.value.stale),
      updatedAt: vue.computed(() => state.value.updatedAt),
      state: view,
      refetch: () => current().refetch(),
    };
  }

  function useInfiniteQuery<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: vue.MaybeRefOrGetter<Omit<A, "cursor">>,
                                                                     options?: vue.MaybeRefOrGetter<QueryOptions<Slice<T>[]>>): InfiniteRefs<T> {
    const { state, current } = follow(call as Queryable<never, unknown>, args, options as vue.MaybeRefOrGetter<QueryOptions<never>>,
      (a, o): InfiniteQuery<T> => cache.infinite(call, a, o as QueryOptions<Slice<T>[]>));
    return {
      data: vue.computed(() => state.value.data),
      error: vue.computed(() => state.value.error),
      status: vue.computed(() => state.value.status),
      fetching: vue.computed(() => state.value.fetching),
      stale: vue.computed(() => state.value.stale),
      updatedAt: vue.computed(() => state.value.updatedAt),
      items: vue.computed(() => state.value.items),
      hasNext: vue.computed(() => state.value.hasNext),
      state,
      refetch: () => current().refetch(),
      fetchNext: () => current().fetchNext(),
    };
  }

  function useMutation<A, R, C = unknown>(call: Mutable<A, R>, options: MutationOptions<A, R, C> = {}): MutationRefs<A, R> {
    const mutation: Mutation<A, R, C> = cache.mutation(call, options);
    const state = vue.shallowRef(mutation.get());
    const stop = mutation.subscribe(() => {
      state.value = mutation.get();
    });
    vue.onScopeDispose(stop);
    return {
      status: vue.computed(() => state.value.status),
      data: vue.computed(() => state.value.data),
      error: vue.computed(() => state.value.error),
      mutate: mutation.mutate,
      mutateAsync: mutation.mutateAsync,
      reset: mutation.reset,
    };
  }

  return { useQuery, useInfiniteQuery, useMutation };
}
